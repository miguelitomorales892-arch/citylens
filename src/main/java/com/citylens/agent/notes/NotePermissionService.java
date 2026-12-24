package com.citylens.agent.notes;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.notes.NotePermissionMapper.Entry;
import com.citylens.agent.session.TurnStore.Login;
import com.citylens.reliability.RateLimiter;
import com.citylens.service.IAgentNoteService;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Service
@ConditionalOnProperty(
    name = {"citylens.agent.v2.enabled", "citylens.agent.note-daily-enabled"},
    havingValue = "true")
public class NotePermissionService implements IAgentNoteService {
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private final NotePermissionMapper db;
  private final RateLimiter limits;
  private final TransactionTemplate tx;
  private final boolean accepting;

  NotePermissionService(
      NotePermissionMapper db,
      RateLimiter limits,
      TransactionTemplate transactions,
      @Value("${citylens.agent.note-sync-enabled:false}") boolean sync,
      @Value("${citylens.agent.note-delta-enabled:false}") boolean delta) {
    this.db = db;
    this.limits = limits;
    tx = new TransactionTemplate(transactions.getTransactionManager());
    tx.setTimeout(3);
    accepting = sync && delta;
  }

  private long author(String token, String operation) {
    String user = new Login(token).user();
    String scope = "agent:notes:" + operation + ":";
    if (!limits.allow(scope + user, 30, 60000) || !limits.allow(scope + "all", 120, 60000)) {
      throw new TurnFailure(429);
    }
    return Long.parseLong(user);
  }

  private static long id(String value) {
    if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
      throw new TurnFailure(400);
    }
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException invalid) {
      throw new TurnFailure(400);
    }
  }

  private Item display(Entry n) {
    boolean eligible =
        accepting
            && n.shop() > 0
            && (!n.approved() || n.current())
            && !new NoteChange.Source(n.id(), n.shop(), n.digest(), 1, 1, n.text())
                .split(1)
                .isEmpty();
    return new Item(
        Long.toString(n.id()),
        n.title(),
        n.version(),
        n.approved(),
        eligible,
        eligible ? n.text() : "");
  }

  @Override
  public Page list(String before, String token) {
    var rows = db.page(author(token, "list"), before == null ? Long.MAX_VALUE : id(before));
    return new Page(rows.stream().limit(8).map(this::display).toList(), rows.size() > 8);
  }

  record Choice(long id, String version, String action) {
    static Choice parse(byte[] input) {
      try {
        if (input.length > 512) {
          throw new TurnFailure(400);
        }
        var root =
            JSON.readTree(
                StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input)).toString());
        String version = root.path("version").stringValue();
        String action = root.path("action").stringValue();
        if (!root.isObject()
            || root.size() != 3
            || !root.path("id").isString()
            || !root.path("version").isString()
            || !root.path("action").isString()
            || version == null
            || !version.matches("[0-9a-f]{64}")
            || !("grant".equals(action) || "revoke".equals(action))) {
          throw new TurnFailure(400);
        }
        return new Choice(NotePermissionService.id(root.path("id").stringValue()), version, action);
      } catch (CharacterCodingException | RuntimeException invalid) {
        throw new TurnFailure(400);
      }
    }
  }

  @Override
  public void change(byte[] input, String token) {
    var choice = Choice.parse(input);
    long author = author(token, choice.action());
    tx.executeWithoutResult(
        status -> {
          if (!Integer.valueOf(1).equals(db.lockControl())) {
            throw new TurnFailure(503);
          }
          var current = db.own(author, choice.id());
          if (current == null) {
            throw new TurnFailure(404);
          }
          if (!choice.version().equals(current.version())) {
            throw new TurnFailure(409);
          }
          if ("revoke".equals(choice.action())) {
            if (!current.approved() || db.revoke(author, choice.id()) != 1) {
              throw new TurnFailure(409);
            }
          } else if (current.approved()
              || !display(current).eligible()
              || db.grant(author, current) < 1) {
            throw new TurnFailure(409);
          }
        });
  }
}
