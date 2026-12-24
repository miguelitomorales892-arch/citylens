package com.citylens.agent.session;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnFailure.Stage;
import com.citylens.agent.dto.TurnReply.Grants;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.utils.RedisConstants;
import com.citylens.utils.UserHolder;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/** 消费者站内对话。短期去重及条件均在 Redis，跨 JVM 不依赖内存锁。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class TurnStore {
  private static final long GRANT_MS = 800;
  private final StringRedisTemplate redis;
  private final StringRedisTemplate grantWriter;
  private final StringRedisTemplate grantReader;
  private final MeterRegistry meters;
  private final DefaultRedisScript<String> script = new DefaultRedisScript<>();
  private final DefaultRedisScript<String> confirm = new DefaultRedisScript<>();
  private final DefaultRedisScript<Long> progress = new DefaultRedisScript<>();

  @Autowired
  public TurnStore(StringRedisTemplate redis, GrantRedis grants, MeterRegistry meters) {
    this(redis, grants.write(), grants.confirm(), meters);
  }

  public TurnStore(
      StringRedisTemplate redis,
      StringRedisTemplate grantWriter,
      StringRedisTemplate grantReader,
      MeterRegistry meters) {
    this.redis = redis;
    this.grantWriter = grantWriter;
    this.grantReader = grantReader;
    this.meters = meters;
    script.setLocation(new ClassPathResource("agent/turn.lua"));
    script.setResultType(String.class);
    confirm.setLocation(new ClassPathResource("agent/confirm-grant.lua"));
    confirm.setResultType(String.class);
    progress.setLocation(new ClassPathResource("agent/progress.lua"));
    progress.setResultType(Long.class);
  }

  public record Receipt(
      String state,
      String requestId,
      String sessionId,
      long version,
      String outcome,
      Grants grants,
      String reference,
      String filters,
      String listing) {}

  public static final class Login {
    private final String user;
    private final String token;
    private final String owner;

    public Login(String token) {
      if (UserHolder.getUser() == null
          || UserHolder.getUser().getId() == null
          || token == null
          || token.isBlank()) {
        throw new TurnFailure(401);
      }
      this.user = String.valueOf(UserHolder.getUser().getId());
      this.token = token;
      this.owner = stamp("agent:v2:consumer", user);
    }

    public String user() {
      return user;
    }

    private String stamp(String... parts) {
      try {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(token.getBytes(UTF_8), "HmacSHA256"));
        for (String part : parts) {
          mac.update(part.getBytes(UTF_8));
          mac.update((byte) 0);
        }
        return HexFormat.of().formatHex(mac.doFinal());
      } catch (GeneralSecurityException unavailable) {
        throw new TurnFailure(503);
      }
    }

    private String fingerprint(TurnRequest input) {
      return stamp(
          owner,
          input.clientTurnId(),
          input.sessionId(),
          String.valueOf(input.expectedVersion()),
          input.operation(),
          input.argument(),
          input.message(),
          input.listVersion(),
          input.location() == null ? "" : Double.toString(input.location().x()),
          input.location() == null ? "" : Double.toString(input.location().y()));
    }
  }

  public Receipt begin(Login login, TurnRequest input) {
    return execute(
        login,
        input.clientTurnId(),
        "begin",
        login.fingerprint(input),
        input.sessionId(),
        String.valueOf(input.expectedVersion()),
        input.operation(),
        switch (input.operation()) {
          case "grant", "revoke", "clear" -> input.argument();
          default -> "";
        },
        random(),
        random(),
        "",
        "");
  }

  public Receipt lookup(Login login, String tid) {
    return execute(login, tid, "get", "", "", "", "", "", "", "", "", "");
  }

  /** 订阅与事件发送只核对身份、授权版本和本次执行，不走会重新读取业务数据的回查。 */
  public boolean canStream(Login login, String tid, String attempt, boolean completed) {
    try {
      return Long.valueOf(1L)
          .equals(
              redis.execute(
                  progress,
                  List.of(RedisConstants.LOGIN_USER_KEY + login.token, "agent:v2:turn:" + tid),
                  login.user,
                  login.owner,
                  tid,
                  attempt,
                  completed ? "completed" : "processing"));
    } catch (DataAccessException failure) {
      throw TurnFailure.unavailable(Stage.LOOKUP, failure);
    }
  }

  public Receipt commit(Login login, TurnRequest input, String attempt, String outcome) {
    return commit(
        login, input, attempt, outcome, "", "", outcome.equals("selected") ? input.argument() : "");
  }

  public Receipt commit(
      Login login,
      TurnRequest input,
      String attempt,
      String outcome,
      String filters,
      String listing,
      String reference) {
    return execute(
        login,
        input.clientTurnId(),
        "commit",
        "",
        "",
        "",
        outcome,
        reference,
        attempt,
        "",
        filters,
        listing);
  }

  private Receipt execute(
      Login login,
      String tid,
      String step,
      String digest,
      String sid,
      String version,
      String operation,
      String arg,
      String attempt,
      String newSession,
      String filters,
      String listing) {
    Stage stage =
        switch (step) {
          case "begin" -> Stage.BEGIN;
          case "get" -> Stage.LOOKUP;
          default -> Stage.COMMIT;
        };
    List<String> keys =
        List.of(
            RedisConstants.LOGIN_USER_KEY + login.token,
            "agent:v2:turn:" + tid,
            "agent:v2:seen:" + tid);
    boolean granting = stage == Stage.BEGIN && operation.equals("grant");
    long start = System.nanoTime();
    String deadline = granting ? Long.toString(System.currentTimeMillis() + GRANT_MS) : "";
    String response;
    try {
      response =
          (granting ? grantWriter : redis).execute(
              script,
              keys,
              step,
              login.user,
              login.owner,
              tid,
              digest,
              sid,
              version,
              operation,
              arg,
              attempt,
              newSession,
              filters,
              listing,
              deadline);
      if (granting && expired(start)) {
        throw TurnFailure.expiredGrant();
      }
    } catch (DataAccessException failure) {
      if (!granting
          || !(failure instanceof QueryTimeoutException)
          || expired(start)) {
        throw TurnFailure.unavailable(stage, failure);
      }
      // 只确认这一次授权是否已经完成。绝不重放原脚本、扣减额度或触发业务工具。
      String session = sid.isEmpty() ? newSession : sid;
      try {
        response =
            grantReader.execute(
                confirm,
                List.of(keys.get(0), keys.get(1), "agent:v2:session:" + session),
                login.user,
                login.owner,
                tid,
                digest,
                session,
                version,
                arg,
                attempt,
                deadline);
      } catch (DataAccessException unavailable) {
        throw TurnFailure.unavailable(Stage.CONFIRM, unavailable);
      }
      if (response == null || response.equals("503") || expired(start)) {
        throw TurnFailure.unavailable(Stage.CONFIRM, failure);
      }
      if (response.startsWith("completed|")) {
        meters.counter("citylens.agent.grant.confirmed").increment();
      }
    }
    if ("503".equals(response)) {
      throw TurnFailure.expiredGrant();
    }
    if (response == null) {
      throw TurnFailure.unavailable(stage, new IllegalStateException());
    }
    String[] fields = response.split("\\|", -1);
    if (fields.length == 1) {
      throw new TurnFailure(Integer.parseInt(fields[0]));
    }
    return new Receipt(
        fields[0],
        fields[1],
        fields[2],
        Long.parseLong(fields[3]),
        fields[4],
        new Grants(fields[5].equals("1"), fields[6].equals("1")),
        fields[7],
        fields[8],
        fields[9]);
  }

  private static boolean expired(long start) {
    return Thread.currentThread().isInterrupted()
        || System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(GRANT_MS);
  }

  private static String random() {
    return UUID.randomUUID().toString().replace("-", "");
  }
}
