package com.citylens.agent.orchestration;

import com.citylens.agent.dto.TurnReply;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 只记录服务端关联号、受控维度和计数。请求编号不进入指标标签。 */
final class TurnTrace {
  private static final Logger LOG = LoggerFactory.getLogger(TurnTrace.class);
  private static final Pattern REQUEST = Pattern.compile("[0-9a-f]{32}");
  private static final Set<String> INTENTS =
      Set.of("find_shops", "categories", "order", "control", "voucher", "replay", "message");
  private static final Set<String> RESULTS =
      Set.of(
          "ok",
          "empty",
          "partial",
          "clarify",
          "refused",
          "unavailable",
          "processing",
          "expired",
          "failed");

  private TurnTrace() {}

  static TurnReply record(MeterRegistry meters, TurnReply reply, String intent, long elapsed) {
    String id = reply.requestId();
    String request = id != null && REQUEST.matcher(id).matches() ? id : "none";
    String status = reply.status() == null ? reply.executionState() : reply.status();
    String result = status != null && RESULTS.contains(status) ? status : "other";
    String route = INTENTS.contains(intent) ? intent : "other";
    String tools = tools(reply, route);
    int count = candidates(reply);
    String reason = result.equals("unavailable") ? "unavailable" : "none";
    if (reply.notes() != null && reply.notes().degraded()
        || reply.comparison() != null
            && reply.comparison().notes() != null
            && reply.comparison().notes().degraded()) {
      reason = "notes_degraded";
    } else if (result.equals("partial")) {
      reason = "incomplete";
    }
    LOG.info(
        "AgentTurn request={} intent={} tools={} elapsedMs={} candidates={} result={} reason={}",
        request,
        route,
        tools,
        TimeUnit.NANOSECONDS.toMillis(elapsed),
        count,
        result,
        reason);
    meters
        .timer("citylens.agent.turn", "intent", route, "result", result, "reason", reason)
        .record(elapsed, TimeUnit.NANOSECONDS);
    return reply;
  }

  private static String tools(TurnReply reply, String route) {
    if (reply.diagnosis() != null) {
      return "orders";
    }
    if (reply.coverage() != null || reply.notes() != null || reply.filters() != null) {
      String shops = reply.coverage() != null ? "shops_vouchers" : "shops";
      return reply.notes() != null
              || reply.comparison() != null && reply.comparison().notes() != null
          ? shops + "_notes"
          : shops;
    }
    return route;
  }

  private static int candidates(TurnReply reply) {
    if (reply.coverage() != null) {
      return reply.coverage().eligibleOnPage();
    }
    if (reply.notes() != null) {
      return reply.notes().eligible();
    }
    if (reply.diagnosis() != null) {
      return reply.diagnosis().candidates().size() + reply.diagnosis().records().size();
    }
    return reply.cards() == null ? 0 : reply.cards().size();
  }
}
