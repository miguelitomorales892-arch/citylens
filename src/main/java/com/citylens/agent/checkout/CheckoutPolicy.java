package com.citylens.agent.checkout;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.utils.UserHolder;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 日常站登录身份与隔离站显式名单互斥。模式关闭后仅保留原登录身份的结果回查。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public final class CheckoutPolicy {
  private static final int MAX_USERS_PER_OPERATION = 512;
  private static final long WINDOW = TimeUnit.MINUTES.toNanos(1);
  private final Set<String> users;
  private final String mode;
  private final boolean daily;
  private final Map<String, Map<String, ArrayDeque<Long>>> limits =
      Map.of("draft", new HashMap<>(), "confirm", new HashMap<>(), "result", new HashMap<>());

  CheckoutPolicy(String users, String mode, boolean mock, boolean sandbox, boolean external) {
    this(users, mode, mock, sandbox, external, false);
  }

  @Autowired
  public CheckoutPolicy(
      @Value("${citylens.agent.checkout-users:}") String users,
      @Value("${citylens.agent.checkout-mode:off}") String mode,
      @Value("${citylens.payment.mock-enabled:false}") boolean mock,
      @Value("${citylens.payment.sandbox-enabled:false}") boolean sandbox,
      @Value("${CITYLENS_PAYMENT_ALIPAY_ENABLED:false}") boolean external,
      @Value("${citylens.agent.checkout-daily-enabled:false}") boolean dailyEnabled) {
    boolean safe = mock && !sandbox && !external;
    daily = safe && dailyEnabled && users.isBlank();
    this.users =
        safe && !dailyEnabled && users.matches("[1-9][0-9]{0,18}(,[1-9][0-9]{0,18}){0,63}")
            ? Set.copyOf(Arrays.asList(users.split(",")))
            : Set.of();
    this.mode = mode;
  }

  public boolean daily() {
    return daily;
  }

  private boolean allowed(String user) {
    if (!daily) {
      return user != null && users.contains(user);
    }
    var principal = UserHolder.getUser();
    return principal != null
        && principal.getId() != null
        && principal.getId() > 0
        && principal.getId().toString().equals(user);
  }

  public boolean visible(String user, long pay) {
    return allowed(user) && (!daily && mode.equals("draft") || writable(pay));
  }

  boolean writable(long pay) {
    return mode.equals("paid") || mode.equals("free") && pay == 0;
  }

  synchronized void access(String user, String operation) {
    if (!allowed(user)
        || !(operation.equals("result")
            || operation.equals("draft") && visible(user, 0)
            || operation.equals("confirm") && writable(0))) {
      throw new TurnFailure(403);
    }
    long now = System.nanoTime();
    var buckets = limits.get(operation);
    // 分操作限容，满时仅释放整分钟无请求的账号，避免重置活跃限额或挤占结果回查。
    if (buckets.size() >= MAX_USERS_PER_OPERATION && !buckets.containsKey(user)) {
      buckets.values().removeIf(times -> now - times.getLast() >= WINDOW);
      if (buckets.size() >= MAX_USERS_PER_OPERATION) {
        throw new TurnFailure(429);
      }
    }
    var window = buckets.computeIfAbsent(user, unused -> new ArrayDeque<>());
    while (!window.isEmpty() && now - window.getFirst() >= WINDOW) {
      window.removeFirst();
    }
    if (window.size() >= 30) {
      throw new TurnFailure(429);
    }
    window.addLast(now);
  }
}
