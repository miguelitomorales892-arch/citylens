package com.citylens.agent.checkout;

import com.citylens.agent.dto.TurnFailure;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 隔离站显式名单，开关关闭时仅保留同一登录身份的结果回查。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public final class CheckoutPolicy {
  private final Set<String> users;
  private final String mode;
  private final Map<String, ArrayDeque<Long>> limits = new HashMap<>();

  public CheckoutPolicy(
      @Value("${citylens.agent.checkout-users:}") String users,
      @Value("${citylens.agent.checkout-mode:off}") String mode,
      @Value("${citylens.payment.mock-enabled:false}") boolean mock,
      @Value("${citylens.payment.sandbox-enabled:false}") boolean sandbox,
      @Value("${CITYLENS_PAYMENT_ALIPAY_ENABLED:false}") boolean external) {
    this.users =
        mock && !sandbox && !external && users.matches("[1-9][0-9]{0,18}(,[1-9][0-9]{0,18}){0,63}")
            ? Set.copyOf(Arrays.asList(users.split(",")))
            : Set.of();
    this.mode = mode;
  }

  public boolean visible(String user, long pay) {
    return user != null && users.contains(user) && (mode.equals("draft") || writable(pay));
  }

  boolean writable(long pay) {
    return mode.equals("paid") || mode.equals("free") && pay == 0;
  }

  synchronized void access(String user, String operation) {
    if (!users.contains(user)
        || !(operation.equals("result")
            || operation.equals("draft") && visible(user, 0)
            || operation.equals("confirm") && writable(0))) {
      throw new TurnFailure(403);
    }
    var window = limits.computeIfAbsent(operation + ":" + user, unused -> new ArrayDeque<>());
    long now = System.nanoTime();
    while (!window.isEmpty() && now - window.getFirst() >= TimeUnit.MINUTES.toNanos(1)) {
      window.removeFirst();
    }
    if (window.size() >= 30) {
      throw new TurnFailure(429);
    }
    window.addLast(now);
  }
}
