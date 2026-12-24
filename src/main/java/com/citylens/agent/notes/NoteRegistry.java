package com.citylens.agent.notes;

import com.citylens.agent.client.NoteClient.Candidate;
import com.citylens.agent.client.NoteClient.Change;
import com.citylens.agent.notes.NoteChange.Source;
import com.citylens.agent.notes.NoteEvents.Event;
import com.citylens.agent.notes.NoteMapper.Control;
import com.citylens.agent.notes.NoteMapper.Row;
import com.citylens.agent.notes.NoteSnapshot.Excerpt;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** 组合版专用，未启用时不访问扩展表。短事务只维护清单、待发事件和游标。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
@MapperScan(basePackageClasses = NoteMapper.class, annotationClass = Mapper.class)
class NoteRegistry {
  private final NoteMapper db;
  private final TransactionTemplate tx;
  private final boolean daily;

  NoteRegistry(
      NoteMapper db,
      TransactionTemplate transactions,
      @Value("${citylens.agent.note-daily-enabled:false}") boolean daily) {
    this.db = db;
    this.daily = daily;
    tx = new TransactionTemplate(transactions.getTransactionManager());
    tx.setTimeout(3);
  }

  boolean daily() {
    return daily;
  }

  private Map<Long, Row> catalog(List<Long> ids) {
    var result = new HashMap<Long, Row>();
    db.catalog(ids).forEach(row -> result.put(row.id(), row));
    return result;
  }

  private Map<Long, Source> sources(List<Long> ids) {
    var result = new HashMap<Long, Source>();
    db.sources(ids, !daily).forEach(row -> result.put(row.id(), row));
    return result;
  }

  /** 新查询、回查和打开引用都重读。即使任务暂停，原行变更或撤权也立即生效。 */
  Map<Candidate, Excerpt> read(List<Candidate> keys) {
    if (keys.isEmpty() || keys.size() > 100) {
      return Map.of();
    }
    try {
      List<Long> ids = keys.stream().map(k -> Long.valueOf(k.noteId())).distinct().toList();
      var known = catalog(ids);
      long epoch = db.epoch();
      var current = sources(ids);
      var result = new LinkedHashMap<Candidate, Excerpt>();
      for (var key : keys) {
        long id = Long.parseLong(key.noteId());
        Row row = known.get(id);
        Source source = current.get(id);
        if (row == null
            || source == null
            || !row.verified()
            || row.epoch() != epoch
            || !row.change().available()
            || !Long.toString(row.change().version()).equals(key.version())
            || !source.observe(row.change()).equals(row.change())) {
          continue;
        }
        for (var part : source.split(row.change().version())) {
          if (part.segment() == key.segment()) {
            result.put(key, part);
          }
        }
      }
      return Map.copyOf(result);
    } catch (RuntimeException unavailable) {
      return Map.of();
    }
  }

  private Map<Long, Source> refresh(List<Long> ids, Map<Long, Row> known, long epoch) {
    var current = sources(ids);
    for (long id : ids) {
      Row row = known.get(id);
      Source source = current.get(id);
      if (row == null && source == null) {
        continue;
      }
      NoteChange prior = row == null ? null : row.change();
      var next = source == null ? prior.withdraw() : source.observe(prior);
      if (row == null || !next.equals(prior) || row.epoch() != epoch) {
        db.record(next, epoch, UUID.randomUUID().toString().replace("-", ""));
        known.remove(id);
      }
    }
    return current;
  }

  private void scan(Control c) {
    long baseline = c.baseline() == null ? db.baseline() : c.baseline();
    boolean revisit = c.high() >= baseline && c.revisit();
    List<Long> ids;
    long high = c.high();
    long review = c.review();
    if (revisit) {
      // 每边先按主键各取一页，避免 UNION 物化整个清单。复核包含已从许可表消失的编号。
      ids = db.review(review, c.size());
      review = ids.size() < c.size() ? 0 : ids.getLast();
    } else {
      long bound = high < baseline ? baseline : Long.MAX_VALUE;
      ids = db.page(high, bound, c.size());
      if (!ids.isEmpty()) {
        high = ids.getLast();
      }
      if (ids.size() < c.size()) {
        high = Math.max(baseline, high);
      }
    }
    if (!ids.isEmpty()) {
      refresh(ids, catalog(ids), c.epoch());
    }
    db.checkpoint(baseline, high, review, !revisit);
  }

  record Work(int limit, List<Event> events) {}

  Work prepare() {
    return tx.execute(
        status -> {
          var c = db.control();
          if (c == null) {
            return null;
          }
          var due = db.pending(c.size());
          if (due.isEmpty()) {
            // 整批仍在退避时不继续扩大积压。换对账轮次可以重放已耗尽重试的行。
            var waiting = db.waiting(c.epoch(), c.size());
            if (waiting.size() == c.size()) {
              return null;
            }
            scan(c);
            due = db.pending(c.size());
          }
          for (var row : due) {
            db.reserve(row.eventId());
          }
          return new Work(c.size(), due.stream().map(Row::event).toList());
        });
  }

  /** 按最新源行收敛。过期、重复和伪造元数据不能触发正文外发。 */
  List<Change> delivery(List<Event> events) {
    return tx.execute(
        status -> {
          Control c = db.control();
          if (c == null) {
            throw new IllegalStateException("note sync paused");
          }
          var ids = events.stream().map(Event::noteId).distinct().toList();
          var known = catalog(ids);
          var current = refresh(ids, known, c.epoch());
          var result = new ArrayList<Change>();
          int fragments = 0;
          for (var event : events) {
            Row row = known.get(event.noteId());
            if (row != null && !row.verified() && row.event().equals(event)) {
              var change = row.change().delivery(current.get(event.noteId()));
              fragments += change.fragments().size();
              if (result.size() >= c.size() || fragments > 20) {
                break;
              }
              result.add(change);
              known.remove(event.noteId());
            }
          }
          return List.copyOf(result);
        });
  }

  boolean confirm(List<Event> events, List<Change> sent) {
    return tx.execute(
        status -> {
          var confirmed = delivery(events);
          for (var change : sent) {
            if (confirmed.contains(change)) {
              db.confirm(Long.parseLong(change.noteId()), Long.parseLong(change.version()));
            }
          }
          // 超过本批字数预算的消息留在原位，下一次只交付余下部分。
          return delivery(events).isEmpty();
        });
  }
}
