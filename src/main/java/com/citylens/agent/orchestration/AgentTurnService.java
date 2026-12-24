package com.citylens.agent.orchestration;

import com.citylens.agent.client.CategoryPlanner;
import com.citylens.agent.diagnosis.Diagnosis;
import com.citylens.agent.diagnosis.OrderConversation;
import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnReply;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.orchestration.TurnProgress.Sink;
import com.citylens.agent.orchestration.TurnProgress.Stage;
import com.citylens.agent.security.DiscoveryQuestion;
import com.citylens.agent.security.PublicQuestion;
import com.citylens.agent.session.TurnStore;
import com.citylens.agent.session.TurnStore.Login;
import com.citylens.agent.session.TurnStore.Receipt;
import com.citylens.agent.tools.AgentLimit;
import com.citylens.agent.tools.AgentReadTools;
import com.citylens.agent.tools.AgentReadTools.Reading;
import com.citylens.reliability.RateLimiter;
import com.citylens.service.IAgentTurnService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 登记、单轮解析、只读查询、原子提交。等待 Python 时不持有数据库连接、事务或分布式锁。 */
@Service
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class AgentTurnService implements IAgentTurnService {
  private static final Logger LOG = LoggerFactory.getLogger(AgentTurnService.class);
  private final TurnStore store;
  private final RateLimiter limits;
  private final CategoryPlanner planner;
  private final AgentReadTools tools;
  private final ShopConversation shops;
  private final OrderConversation orders;
  private final TurnProgress streams;
  private final MeterRegistry meters;

  public AgentTurnService(
      TurnStore store,
      RateLimiter limits,
      CategoryPlanner planner,
      AgentReadTools tools,
      ShopConversation shops,
      OrderConversation orders,
      TurnProgress streams,
      MeterRegistry meters) {
    this.store = store;
    this.limits = limits;
    this.planner = planner;
    this.tools = tools;
    this.meters = meters;
    this.shops = shops;
    this.orders = orders;
    this.streams = streams;
  }

  @Override
  public String reportIncident(TurnFailure problem) {
    // 关联号与客户端输入、账号和会话无关。日志和指标均不接收异常正文。
    String event = UUID.randomUUID().toString().replace("-", "");
    String source = problem.stage().name().toLowerCase(Locale.ROOT);
    LOG.warn(
        "AgentTurnFailure event={} stage={} reason={} status=503",
        event,
        source,
        problem.reason());
    meters
        .counter("citylens.agent.failure", "stage", source, "reason", problem.reason())
        .increment();
    return event;
  }

  private void guard(Login login, String kind, int perUser, int global) {
    try {
      if (!limits.allow("agent:" + kind + ":" + login.user(), perUser, 1000)) {
        throw AgentLimit.TURN_USER.reject(meters);
      }
      if (!limits.allow("agent:" + kind + "-global", global, 1000)) {
        throw AgentLimit.TURN_GLOBAL.reject(meters);
      }
    } catch (DataAccessException unavailable) {
      // 扣减结果未知，不能重试限流。
      throw TurnFailure.unavailable(TurnFailure.Stage.THROTTLE, unavailable);
    }
  }

  @Override
  public TurnReply submit(TurnRequest input, String loginToken) {
    long start = System.nanoTime();
    Login login = new Login(loginToken);
    if (input.operation().equals("clear") || input.operation().equals("revoke")) {
      guard(login, "control", 4, 32);
    } else {
      guard(login, "post", 8, 64);
    }
    Receipt turn = store.begin(login, input);
    String id = input.clientTurnId();
    if (!turn.state().equals("execute")) {
      if ("clear".equals(turn.outcome()) || "revoke".equals(turn.outcome())) {
        streams.invalidate(turn.sessionId(), turn.version());
      }
      return trace(replay(login, id, turn, input, start), "replay", start);
    }
    String target = OrderConversation.target(input, turn.reference());
    if (target != null) {
      return trace(diagnose(login, id, turn, input, target), "order", start);
    }
    if (!streams.enabled() || !input.operation().equals("message")) {
      return execute(login, turn, input, start, Sink.NONE);
    }
    var stream = streams.start(id, turn.requestId(), turn.sessionId(), turn.version(), start);
    Stage terminal = Stage.INVALIDATED;
    try {
      TurnReply reply = execute(login, turn, input, start, stream);
      if ("completed".equals(reply.executionState())) {
        boolean degraded =
            "unavailable".equals(reply.status())
                || "partial".equals(reply.status())
                || (reply.notes() != null && reply.notes().degraded());
        terminal = degraded ? Stage.DEGRADED : Stage.DONE;
      }
      return reply;
    } finally {
      stream.finish(terminal);
    }
  }

  @Override
  public SseEmitter subscribe(String clientTurnId, String loginToken) {
    Login login = new Login(loginToken);
    if (!streams.enabled()) {
      return null;
    }
    guard(login, "events", 4, 24);
    return streams.subscribe(login, clientTurnId);
  }

  private TurnReply execute(Login login, Receipt turn, TurnRequest input, long start, Sink sink) {
    String id = input.clientTurnId();
    String intent = input.operation().equals("order_options") ? "order_options" : "selected";
    if (input.operation().equals("message")) {
      intent = PublicQuestion.route(input.message());
      String local =
          VoucherConversation.parse(input.message()) == null
              ? ShopConversation.command(input.message())
              : "voucher";
      boolean search =
          intent.equals("clarify") && DiscoveryQuestion.accepts(input.message().strip());
      ShopPlan plan = null;
      if (local != null) {
        plan = ShopPlan.result(local);
      } else if (intent.equals("public") || search) {
        if (search) {
          sink.publish(Stage.PLANNING, null);
        }
        long remaining = TimeUnit.NANOSECONDS.toMillis(remoteDeadline(start) - System.nanoTime());
        plan = planner.plan(turn.requestId(), input.message(), remaining, search);
        intent = plan.outcome();
        meters.counter("citylens.agent.plan", "result", intent).increment();
      }
      if (local != null || (search && !intent.equals("unavailable") && !intent.equals("limited"))) {
        return trace(
            discover(login, id, turn, input, plan, false, start, sink),
            "voucher".equals(local) ? "voucher" : "find_shops",
            start);
      }
    }
    Reading result = read(login, intent, input.argument());
    Receipt committed = store.commit(login, input, turn.requestId(), result.outcome());
    String route =
        switch (input.operation()) {
          case "message" -> "message";
          case "order_options" -> "order";
          default -> "control";
        };
    return trace(
        render(id, committed, result), intent.equals("categories") ? intent : route, start);
  }

  private TurnReply trace(TurnReply reply, String intent, long start) {
    return TurnTrace.record(meters, reply, intent, System.nanoTime() - start);
  }

  // 八秒轮次中最后 500ms 留给会话提交、权限复核及响应组装。回查沿用请求起点。
  static long remoteDeadline(long start) {
    return start + TimeUnit.MILLISECONDS.toNanos(8000 - 500);
  }

  @Override
  public TurnReply lookup(String clientTurnId, String loginToken) {
    long start = System.nanoTime();
    Login login = new Login(loginToken);
    guard(login, "get", 12, 120);
    return trace(
        replay(login, clientTurnId, store.lookup(login, clientTurnId), null, start),
        "replay",
        start);
  }

  private TurnReply discover(
      Login login,
      String id,
      Receipt turn,
      TurnRequest input,
      ShopPlan plan,
      boolean replay,
      long start,
      Sink sink) {
    ShopConversation.View answer;
    try {
      answer = shops.answer(login.user(), turn, input, plan, remoteDeadline(start), sink);
    } catch (RuntimeException failure) {
      boolean limited = failure instanceof TurnFailure t && t.status() == 429;
      String outcome = limited ? "limited" : "unavailable";
      Receipt current =
          replay ? store.lookup(login, id) : store.commit(login, input, turn.requestId(), outcome);
      return render(id, current, new Reading(outcome));
    }
    Receipt current =
        replay
            ? store.lookup(login, id)
            : store.commit(
                login,
                input,
                turn.requestId(),
                "discover",
                answer.conditions(),
                answer.references(),
                answer.orderReference());
    if (!current.state().equals("completed")) {
      return progress(id, current);
    }
    if (!turn.requestId().equals(current.requestId())) {
      throw new TurnFailure(409);
    }
    meters.counter("citylens.agent.answer", "status", answer.status()).increment();
    return answer.reply(id, current);
  }

  private TurnReply diagnose(
      Login login, String id, Receipt turn, TurnRequest input, String target) {
    Diagnosis result;
    try {
      result = orders.read(login.user(), target);
      if (input != null && input.message().contains("两次") && !target.startsWith("pair:")) {
        result =
            new Diagnosis(
                result.status(),
                result.text() + "没有两次操作各自的回执，无法据此判断两次点击是否同号。",
                result.candidates(),
                result.records());
      }
    } catch (RuntimeException failure) {
      int status = failure instanceof TurnFailure t ? t.status() : 503;
      String outcome =
          switch (status) {
            case 404 -> "denied";
            case 429 -> "limited";
            default -> "unavailable";
          };
      Receipt current =
          input == null
              ? store.lookup(login, id)
              : store.commit(login, input, turn.requestId(), outcome);
      return render(id, current, new Reading(outcome));
    }
    // 仅保存本人所属的查询引用。回查同样重新授权、读取，并核实并发清空或撤权。
    Receipt current =
        input == null
            ? store.lookup(login, id)
            : store.commit(
                login,
                input,
                turn.requestId(),
                "diagnosis",
                "",
                "",
                OrderConversation.pin(target, result));
    if (!current.state().equals("completed")) {
      return progress(id, current);
    }
    if (!turn.requestId().equals(current.requestId())) {
      throw new TurnFailure(409);
    }
    meters.counter("citylens.agent.answer", "status", result.status()).increment();
    return new TurnReply(
        id,
        current.requestId(),
        current.sessionId(),
        current.version(),
        "completed",
        result.status(),
        result.text(),
        java.util.List.of(),
        current.grants(),
        Instant.now(),
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        result,
        null,
        null,
        null,
        null);
  }

  private TurnReply replay(Login login, String id, Receipt turn, TurnRequest input, long start) {
    if (!turn.state().equals("completed")) {
      return progress(id, turn);
    }
    if (turn.outcome().equals("diagnosis")) {
      return diagnose(login, id, turn, null, turn.reference());
    }
    if (turn.outcome().equals("discover")) {
      return discover(login, id, turn, input, ShopPlan.result("replay"), true, start, Sink.NONE);
    }
    Reading result = read(login, turn.outcome(), turn.reference());
    if (turn.outcome().equals("categories")
        || turn.outcome().equals("selected")
        || turn.outcome().equals("order_options")) {
      // 回查期间仍可能退出、清空或切换授权。读取结束后再次核对权限和版本。
      Receipt current = store.lookup(login, id);
      if (!current.state().equals("completed")) {
        return progress(id, current);
      }
      if (!turn.requestId().equals(current.requestId())) {
        throw new TurnFailure(409);
      }
    }
    return render(id, turn, result);
  }

  private Reading read(Login login, String intent, String argument) {
    try {
      return tools.read(login.user(), intent, argument);
    } catch (TurnFailure failure) {
      return new Reading(failure.status() == 429 ? "limited" : "unavailable");
    } catch (RuntimeException unavailable) {
      return new Reading("unavailable");
    }
  }

  private static TurnReply progress(String id, Receipt turn) {
    return new TurnReply(
        id,
        turn.requestId(),
        turn.sessionId(),
        turn.version(),
        turn.state(),
        null,
        null,
        null,
        null,
        null);
  }

  private TurnReply render(String id, Receipt turn, Reading result) {
    if (!turn.state().equals("completed")) {
      return progress(id, turn);
    }
    String status = "ok";
    String text;
    switch (result.outcome()) {
      case "categories" -> {
        if (result.cards().isEmpty()) {
          status = "empty";
          text = "目前没有可展示的店铺分类。";
        } else {
          text = "当前共有 " + result.cards().size() + " 个店铺分类。";
        }
      }
      case "selected" -> text = "已核实这是你的订单。详情和最新状态请在我的订单中查看。";
      case "order_options" -> text = "请选择本人订单。";
      case "grant" -> text = "授权已记录，仅本次会话有效。";
      case "revoke" -> text = "授权已撤回，旧结果已失效。";
      case "clear" -> text = "对话已清空。";
      case "denied" -> throw new TurnFailure(404);
      case "limited" -> throw new TurnFailure(429);
      case "clarify" -> {
        status = "clarify";
        text = "可以找美食、咖啡等店铺，或查看分类。查询本人记录请从我的订单选择，其他业务请使用原页面。";
      }
      case "refused" -> {
        status = "refused";
        text = "助手不能代为交易或改动业务记录，请在原页面自行操作。";
      }
      default -> {
        status = "unavailable";
        text = "助手暂时无法核实，请使用首页的分类或原业务入口。";
        LOG.warn("Agent request={} outcome=unavailable", turn.requestId());
      }
    }
    meters.counter("citylens.agent.answer", "status", status).increment();
    return new TurnReply(
        id,
        turn.requestId(),
        turn.sessionId(),
        turn.version(),
        "completed",
        status,
        text,
        result.cards(),
        turn.grants(),
        Instant.now());
  }
}
