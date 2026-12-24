package com.citylens.agent.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.citylens.agent.notes.NoteEvents.Event;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class NoteEventsTest {
  private static final String TOPIC = "citylens.agent.note.v1";
  private static final TopicPartition PARTITION = new TopicPartition(TOPIC, 0);
  private static final String ID = "0123456789abcdef0123456789abcdef";
  private static final Event CHANGE = new Event(ID, 42, "upsert", 7);
  private static final Event DELETE = new Event("b".repeat(32), 42, "delete", 8);
  private static final JsonMapper JSON = new JsonMapper();
  private final MockConsumer<String, String> reader =
      new MockConsumer<>(OffsetResetStrategy.EARLIEST);
  private final MockProducer<String, String> writer =
      new MockProducer<>(true, new StringSerializer(), new StringSerializer());

  private NoteEvents open() {
    reader.updatePartitions(TOPIC, List.of(new PartitionInfo(TOPIC, 0, null, null, null)));
    reader.updateBeginningOffsets(Map.of(PARTITION, 50L));
    return new KafkaNoteEvents(reader, () -> writer);
  }

  private void queue(long offset, String key, String value) {
    reader.addRecord(new ConsumerRecord<>(TOPIC, 0, offset, key, value));
  }

  @Test
  void usesDedicatedGroupWithoutAutoCommitOrTopicCreation() {
    var config = KafkaNoteEvents.consumerConfig("kafka:9092");
    assertEquals("citylens-agent-note-v1", config.get("group.id"));
    assertEquals(false, config.get("enable.auto.commit"));
    assertEquals(false, config.get("allow.auto.create.topics"));
    assertEquals("earliest", config.get("auto.offset.reset"));
    assertEquals(10, config.get("max.poll.records"));
    assertThrows(
        IllegalStateException.class,
        () -> new KafkaNoteEvents(reader, () -> fail("缺少专用主题时不得创建生产者")));
    assertTrue(reader.closed());
  }

  @Test
  void sendsMetadataOnlyWithStableKeyAndClosesBothClients() {
    try (var events = open()) {
      assertEquals(Set.of(PARTITION), reader.assignment());
      events.publish(List.of(CHANGE, DELETE));
      assertEquals(2, writer.history().size());
      for (var record : writer.history()) {
        assertEquals(TOPIC, record.topic());
        assertEquals("42", record.key());
        assertEquals(
            Set.of("eventId", "noteId", "operation", "version"),
            JSON.readTree(record.value()).propertyNames());
      }
      writer.sendException = new KafkaException("broker unavailable");
      assertThrows(KafkaException.class, () -> events.publish(List.of(CHANGE)));
    }
    assertTrue(reader.closed());
    assertTrue(writer.closed());
  }

  @Test
  void rejectsOversizedBatchesAndInvalidMetadata() {
    assertThrows(IllegalArgumentException.class, () -> new Event("bad", 42, "upsert", 7));
    assertThrows(IllegalArgumentException.class, () -> new Event(ID, 0, "upsert", 7));
    assertThrows(IllegalArgumentException.class, () -> new Event(ID, 42, "update", 7));
    assertThrows(IllegalArgumentException.class, () -> new Event(ID, 42, "delete", 0));
    try (var events = open()) {
      assertThrows(
          IllegalArgumentException.class, () -> events.publish(Collections.nCopies(11, CHANGE)));
      assertTrue(writer.history().isEmpty());
      assertThrows(IllegalArgumentException.class, () -> events.consume(11, event -> true));
      assertThrows(IllegalArgumentException.class, () -> events.consume(0, event -> true));
    }
  }

  @Test
  void commitsOnlyAfterSuccessAndReplaysFailedOrPrefetchedEvents() {
    try (var events = open()) {
      events.publish(List.of(CHANGE, DELETE));
      var first = writer.history().getFirst().value();
      var second = writer.history().getLast().value();
      queue(50, "42", first);
      queue(51, "42", second);
      assertEquals(
          0,
          events.consume(
              10,
              batch -> {
                assertEquals(List.of(CHANGE, DELETE), batch);
                return false;
              }));
      assertTrue(reader.committed(Set.of(PARTITION)).isEmpty());
      queue(50, "42", first);
      queue(51, "42", second);
      assertThrows(
          KafkaException.class,
          () ->
              events.consume(
                  10,
                  event -> {
                    throw new KafkaException("unavailable");
                  }));
      assertTrue(reader.committed(Set.of(PARTITION)).isEmpty());
      queue(50, "42", first);
      queue(51, "42", second);
      queue(52, "42", first);
      assertEquals(2, events.consume(2, List.of(CHANGE, DELETE)::equals));
      assertEquals(52, reader.committed(Set.of(PARTITION)).get(PARTITION).offset());
      queue(52, "42", first);
      assertEquals(1, events.consume(1, List.of(CHANGE)::equals));
      assertEquals(53, reader.committed(Set.of(PARTITION)).get(PARTITION).offset());
    }
  }

  @Test
  void malformedOrMismatchedPayloadNeverReachesHandlerOrAdvancesOffset() {
    try (var events = open()) {
      var value = JSON.writeValueAsString(CHANGE);
      for (String invalid :
          List.of(
              "{",
              value + "{}",
              value.replace("}", ",\"body\":\"private\"}"),
              value.replace("}", ",\"version\":9}"),
              value.replace("42", "\"42\""),
              value.replace("upsert", "other"),
              value.replace("42", "43"))) {
        queue(50, "42", invalid);
        assertThrows(
            IllegalArgumentException.class, () -> events.consume(1, event -> fail("无效事件不得交给业务处理")));
        assertTrue(reader.committed(Set.of(PARTITION)).isEmpty());
      }
    }
  }
}
