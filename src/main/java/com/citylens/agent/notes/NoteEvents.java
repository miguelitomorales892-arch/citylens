package com.citylens.agent.notes;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 只由组合版单实例任务按需打开。调用方在同一线程内投递、处理并关闭。 */
interface NoteEvents extends AutoCloseable {
  record Event(String eventId, long noteId, String operation, long version) {
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");

    public Event {
      if (eventId == null
          || !ID.matcher(eventId).matches()
          || noteId <= 0
          || !("upsert".equals(operation) || "delete".equals(operation))
          || version <= 0) {
        throw new IllegalArgumentException("invalid note event");
      }
    }
  }

  static NoteEvents open(String brokers) {
    return new KafkaNoteEvents(
        new KafkaConsumer<>(
            KafkaNoteEvents.consumerConfig(brokers),
            new StringDeserializer(),
            new StringDeserializer()),
        () ->
            new KafkaProducer<>(
                KafkaNoteEvents.producerConfig(brokers),
                new StringSerializer(),
                new StringSerializer()));
  }

  void publish(List<Event> events);

  int consume(int limit, Predicate<List<Event>> handle);

  @Override
  void close();
}

final class KafkaNoteEvents implements NoteEvents {
  private static final String TOPIC = "citylens.agent.note.v1";
  private static final int MAX_BATCH = 10;
  private static final Duration API_TIMEOUT = Duration.ofSeconds(2);
  private static final Duration CLOSE_TIMEOUT = Duration.ofMillis(500);
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private final Consumer<String, String> reader;
  private final Producer<String, String> writer;

  static Map<String, Object> consumerConfig(String brokers) {
    return Map.of(
        "bootstrap.servers",
        brokers,
        "group.id",
        "citylens-agent-note-v1",
        "allow.auto.create.topics",
        false,
        "enable.auto.commit",
        false,
        "auto.offset.reset",
        "earliest",
        "max.poll.records",
        MAX_BATCH,
        "max.partition.fetch.bytes",
        16384,
        "fetch.max.bytes",
        131072,
        "request.timeout.ms",
        2000,
        "enable.metrics.push",
        false);
  }

  static Map<String, Object> producerConfig(String brokers) {
    return Map.of(
        "bootstrap.servers",
        brokers,
        "acks",
        "all",
        "enable.idempotence",
        true,
        "buffer.memory",
        262144L,
        "max.request.size",
        16384,
        "max.block.ms",
        1200,
        "request.timeout.ms",
        1500,
        "delivery.timeout.ms",
        2600,
        "enable.metrics.push",
        false);
  }

  KafkaNoteEvents(Consumer<String, String> reader, Supplier<Producer<String, String>> factory) {
    this.reader = reader;
    try {
      // 先检查专用主题。部署侧也须关闭自动建主题，生产者没有对应的客户端开关。
      var partitions = reader.partitionsFor(TOPIC, API_TIMEOUT);
      if (partitions == null || partitions.isEmpty()) {
        throw new IllegalStateException("missing note topic");
      }
      reader.assign(
          partitions.stream().map(p -> new TopicPartition(TOPIC, p.partition())).toList());
      writer = factory.get();
    } catch (RuntimeException failure) {
      reader.close(CLOSE_TIMEOUT);
      throw failure;
    }
  }

  @Override
  public void publish(List<Event> events) {
    if (events.size() > MAX_BATCH) {
      throw new IllegalArgumentException("invalid note batch size");
    }
    var pending = new ArrayList<Future<?>>();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    try {
      for (Event event : List.copyOf(events)) {
        if (System.nanoTime() - deadline >= 0) {
          throw new TimeoutException();
        }
        String key = Long.toString(event.noteId());
        pending.add(writer.send(new ProducerRecord<>(TOPIC, key, JSON.writeValueAsString(event))));
      }
      for (var future : pending) {
        future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("note publish interrupted", interrupted);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IllegalStateException("note publish failed", failure);
    }
  }

  @Override
  public int consume(int limit, Predicate<List<Event>> handle) {
    if (limit < 1 || limit > MAX_BATCH) {
      throw new IllegalArgumentException("invalid note batch size");
    }
    // poll 可能预取超出本批额度的事件。每次从已确认位置恢复，丢失位点时重读保留期内的数据。
    var partitions = reader.assignment();
    var committed = reader.committed(partitions, API_TIMEOUT);
    for (var partition : partitions) {
      var previous = committed.get(partition);
      if (previous == null) {
        reader.seekToBeginning(List.of(partition));
      } else {
        reader.seek(partition, previous.offset());
      }
    }
    var batch = new ArrayList<Event>();
    var offsets = new HashMap<TopicPartition, OffsetAndMetadata>();
    for (var record : reader.poll(Duration.ofSeconds(1))) {
      batch.add(decode(record));
      offsets.put(
          new TopicPartition(TOPIC, record.partition()),
          new OffsetAndMetadata(record.offset() + 1));
      if (batch.size() == limit) {
        break;
      }
    }
    if (batch.isEmpty() || !handle.test(List.copyOf(batch))) {
      return 0;
    }
    reader.commitSync(offsets, API_TIMEOUT);
    return batch.size();
  }

  private static Event decode(ConsumerRecord<String, String> record) {
    if (TOPIC.equals(record.topic())
        && !record.headers().iterator().hasNext()
        && record.value() != null
        && record.value().length() <= 256) {
      try {
        JsonNode node = JSON.readTree(record.value());
        if (node.isObject()
            && node.size() == 4
            && node.path("eventId").isString()
            && node.path("operation").isString()
            && node.path("noteId").isIntegralNumber()
            && node.path("noteId").canConvertToLong()
            && node.path("version").isIntegralNumber()
            && node.path("version").canConvertToLong()
            && Long.toString(node.get("noteId").longValue()).equals(record.key())) {
          return new Event(
              node.get("eventId").stringValue(),
              node.get("noteId").longValue(),
              node.get("operation").stringValue(),
              node.get("version").longValue());
        }
      } catch (JacksonException malformed) {
        // 解析异常可能含有消息原文，不向调用方传递。
      }
    }
    throw new IllegalArgumentException("invalid note event");
  }

  @Override
  public void close() {
    try {
      writer.close(CLOSE_TIMEOUT);
    } finally {
      reader.close(CLOSE_TIMEOUT);
    }
  }
}
