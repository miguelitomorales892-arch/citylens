package com.citylens.agent.orchestration;

import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.dto.ShopPlan.Filters;
import com.citylens.agent.dto.TurnReply;
import com.citylens.agent.dto.TurnReply.Coverage;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.dto.TurnRequest.Location;
import com.citylens.agent.notes.NoteQuestion;
import com.citylens.agent.notes.NoteReview;
import com.citylens.agent.orchestration.TurnProgress.Sink;
import com.citylens.agent.orchestration.TurnProgress.Stage;
import com.citylens.agent.orchestration.VoucherConversation.Focus;
import com.citylens.agent.orchestration.VoucherConversation.Request;
import com.citylens.agent.session.TurnStore.Receipt;
import com.citylens.agent.tools.AgentReadTools;
import com.citylens.agent.tools.ShopDiscovery;
import com.citylens.agent.tools.ShopDiscovery.Item;
import com.citylens.agent.tools.ShopDiscovery.Page;
import com.citylens.agent.tools.ShopDiscovery.Query;
import com.citylens.agent.tools.VoucherTools;
import com.citylens.agent.tools.VoucherTools.Batch;
import com.citylens.agent.tools.VoucherTools.Offer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** 会话只记录已识别条件、有序门店编号及页面引用，不保留原问题、坐标、画像或门店详情。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class ShopConversation {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Pattern REFERENCE =
      Pattern.compile(
          "(?:我选|看看|看下|上一轮说的)?第([一二三四五六七八九十]|十[一二三四五六七八九]|二十|[1-9]|1[0-9]|20)"
              + "家(?:呢|在哪|在哪里|的地址|地址|怎么样)?[？?。]?");
  private final ShopDiscovery discovery;
  private final AgentReadTools tools;
  private final VoucherTools vouchers;

  private final NoteReview notes;

  public ShopConversation(ShopDiscovery discovery, AgentReadTools tools, VoucherTools vouchers) {
    this(discovery, tools, vouchers, null);
  }

  @Autowired
  public ShopConversation(
      ShopDiscovery discovery, AgentReadTools tools, VoucherTools vouchers, NoteReview notes) {
    this.notes = notes;
    this.vouchers = vouchers;
    this.discovery = discovery;
    this.tools = tools;
  }

  record Listing(
      String version,
      int page,
      List<String> ids,
      boolean more,
      String selected,
      String note,
      Window window,
      Focus focus,
      String period,
      NoteQuestion inspection,
      NoteReview.References review,
      NoteReview.References single) {
    @Override
    public String toString() {
      return "Listing[redacted]";
    }

    static Listing missing(String reason) {
      return new Listing(
          null, 1, List.of(), false, null, reason, null, null, null, null, null, null);
    }
  }

  // 业务页号与筛选前的候选页分离。翻页只重查一个窗口，不丢掉本页未展示的合格门店。
  record Window(
      int number,
      int offset,
      List<String> eligible,
      Long screenBill,
      Map<String, String> shown,
      List<String> base) {}

  // 只绑定曾展示的券序及公开条款，重新读取价格、规则与资格，不在会话中存券详情。
  private static String offerDigest(List<Offer> offers) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (Offer o : offers) {
        digest.update(
            JSON.writeValueAsBytes(
                new Object[] {
                  o.id(), o.shopId(), o.title(), o.kind(), o.rules(), o.payCents(), o.faceCents()
                }));
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  public record Card(
      String shopId,
      String typeId,
      String name,
      String area,
      String address,
      Long avgPriceYuan,
      Integer scoreTenths,
      Double x,
      Double y,
      Double distanceMeters,
      String reason,
      List<Offer> vouchers,
      List<NoteReview.Evidence> evidence) {
    static Card from(Item item, List<Offer> offers, List<NoteReview.Evidence> evidence) {
      return new Card(
          item.id(),
          item.typeId(),
          item.name(),
          item.area(),
          item.address(),
          item.avgPrice(),
          item.score(),
          item.x(),
          item.y(),
          item.distance(),
          item.reason(),
          offers,
          evidence);
    }
  }

  public record View(
      Filters filters,
      Listing listing,
      List<Card> cards,
      String status,
      String text,
      Coverage coverage,
      String best,
      NoteReview.Coverage notes) {
    public String conditions() {
      return JSON.writeValueAsString(filters);
    }

    public String references() {
      return JSON.writeValueAsString(listing);
    }

    /** 本人追问只沿用已核实的唯一券号。门店有多张相关券时由用户选定。 */
    public String orderReference() {
      if (listing.focus() == null || listing.selected() == null) {
        return "";
      }
      if (listing.focus().selectedId() != null) {
        return "voucher:" + listing.focus().selectedId();
      }
      var offers =
          cards.stream()
              .filter(card -> listing.selected().equals(card.shopId()))
              .map(Card::vouchers)
              .filter(Objects::nonNull)
              .flatMap(List::stream)
              .toList();
      List<Offer> owned =
          offers.stream()
              .filter(
                  o ->
                      o.ownership() != null
                          && java.util.Set.of(
                                  "held", "unpaid", "used", "cancelled", "refunding", "refunded")
                              .contains(o.ownership()))
              .toList();
      if (owned.size() == 1) {
        return "voucher:" + owned.getFirst().id();
      }
      return offers.size() == 1 ? "voucher:" + offers.getFirst().id() : "choose:";
    }

    public TurnReply reply(String id, Receipt turn) {
      return new TurnReply(
          id,
          turn.requestId(),
          turn.sessionId(),
          turn.version(),
          "completed",
          status,
          text,
          cards,
          turn.grants(),
          Instant.now(),
          filters.values(),
          listing.version(),
          listing.page(),
          listing.more(),
          listing.selected(),
          listing.focus() != null
              ? listing.focus().bill()
              : listing.window() == null ? null : listing.window().screenBill(),
          listing.focus() == null ? null : listing.focus().selectedId(),
          best,
          coverage,
          null,
          notes);
    }
  }

  static String command(String message) {
    return switch (message.strip()) {
      case "下一页", "换一批", "再看一页" -> "next";
      case "上一页" -> "previous";
      case "重新查询", "重新查找", "继续刚才推荐的" -> "refresh";
      default ->
          REFERENCE.matcher(message.strip()).matches()
              ? "reference"
              : NoteQuestion.parse(message) != null
                  ? "notes"
                  : NoteQuestion.timedPreference(message) != null ? "timed" : null;
    };
  }

  private static int index(String text) {
    Matcher match = REFERENCE.matcher(text.strip());
    if (!match.matches()) {
      return -1;
    }
    String n = match.group(1);
    if (Character.isDigit(n.charAt(0))) {
      return Integer.parseInt(n) - 1;
    }
    if (n.equals("二十")) {
      return 19;
    }
    String digits = "一二三四五六七八九十";
    return n.length() == 1 ? digits.indexOf(n) : 10 + digits.indexOf(n.charAt(1));
  }

  private static View clarify(Filters filters, String reason) {
    String prompt =
        switch (reason) {
          case "location" -> "需要你在授权设置中允许定位，再点重新查询。也可以取消范围，改按商圈找店。";
          case "category" -> "想找哪类店？请补充美食、咖啡等店铺分类。";
          case "radius_limit" -> "目前只支持 1 到 5000 米，请确认新的范围。";
          case "offer_stale" -> "券列表已变化或序号无效，请重新查券并确认要看的券。";
          case "choose_shop" -> "请先选择本轮名单中的一家门店，例如“第二家有依据吗”。";
          case "sort" -> "同时指定了两种第一优先级，请选择先按环境偏好还是先按明确排序。";
          case "target" -> "请先找店，再指定本轮名单中的门店，例如“第一家有券吗”。";
          case "total" -> "请确认这是整单金额还是人均预算，例如“整单250元”。";
          case "stale" -> "名单已变化或所选序号无效，请重新查询并确认要看的门店。";
          case "ambiguous" -> "条件有冲突，请说明要保留的分类、关键词或排序。";
          default -> "请先告诉我想找的店铺分类，或直接说推荐店铺。";
        };
    return new View(
        filters, Listing.missing(reason), List.of(), "clarify", prompt, null, null, null);
  }

  public View answer(String user, Receipt turn, TurnRequest input, ShopPlan plan) {
    return answer(user, turn, input, plan, AgentTurnService.remoteDeadline(System.nanoTime()));
  }

  public View answer(String user, Receipt turn, TurnRequest input, ShopPlan plan, long deadline) {
    return answer(user, turn, input, plan, deadline, Sink.NONE);
  }

  View answer(
      String user, Receipt turn, TurnRequest input, ShopPlan plan, long deadline, Sink sink) {
    if (plan.outcome().equals("timed")) {
      plan = NoteQuestion.timedPreference(input.message());
    }
    Filters prior =
        turn.filters().isEmpty() ? Filters.empty() : JSON.readValue(turn.filters(), Filters.class);
    Listing old =
        turn.listing().isEmpty()
            ? Listing.missing("initial")
            : JSON.readValue(turn.listing(), Listing.class);
    String op = plan.outcome();
    boolean replay = op.equals("replay");
    if (replay && old.note() != null) {
      return clarify(prior, old.note());
    }
    if (op.equals("radius_limit")) {
      return clarify(prior, op);
    }
    if (op.equals("unsupported")) {
      return clarify(prior, "ambiguous");
    }
    boolean next = op.equals("next");
    boolean previous = op.equals("previous");
    boolean select = op.equals("reference");
    NoteQuestion question =
        op.equals("notes") ? NoteQuestion.parse(input.message()) : replay ? old.inspection() : null;
    Request request = op.equals("voucher") ? VoucherConversation.parse(input.message()) : null;
    if (request != null && old.version() == null) {
      return clarify(prior, request.mode().equals("amount") ? "total" : "target");
    }
    boolean bound = next || previous || select || request != null || op.equals("notes");
    if (bound
        && (old.version() == null
            || !old.version().equals(input.listVersion())
            || (next && !old.more())
            || (previous && old.page() <= 1))) {
      return clarify(prior, "stale");
    }
    if (op.equals("refresh") && turn.filters().isEmpty()) {
      return clarify(prior, "initial");
    }
    // Changing a category must not silently inherit an incompatible shop-name filter.
    if (plan.changes().containsKey("category")
        && prior.text("keyword") != null
        && !Objects.equals(plan.changes().get("category"), prior.text("category"))
        && !plan.changes().containsKey("keyword")
        && !plan.removals().contains("keyword")) {
      return clarify(prior, "ambiguous");
    }
    Filters f = plan.apply(prior);
    Map<String, String> prefs = new java.util.HashMap<>();
    if (f.values().get("preferences") instanceof Map<?, ?> values) {
      values.forEach((k, v) -> prefs.put((String) k, (String) v));
    }
    if (prefs.containsValue("priority")
        && f.text("sort") != null
        && !f.text("sort").equals("default")) {
      return clarify(prior, "sort");
    }
    String time =
        (!replay && plan.changes().containsKey("preferences.quiet"))
            ? NoteQuestion.time(input.message())
            : "不限时段";
    String period =
        prefs.containsKey("quiet") && time.equals("不限时段") && old.period() != null
            ? old.period()
            : time;
    if (f.nearby() && (!turn.grants().location() || input == null || input.location() == null)) {
      return clarify(f, "location");
    }
    if (f.text("category") == null
        && (!f.on("recommend")
            || (f.pending()
                && !f.nearby()
                && f.text("area") == null
                && f.number("maxPrice") == null))) {
      return clarify(f, "category");
    }
    Location at = f.nearby() ? input.location() : null;
    int page = (bound || replay) ? old.page() + (next ? 1 : previous ? -1 : 0) : 1;
    int pos = select ? index(input.message()) : request == null ? -1 : request.shop() - 1;
    if (question != null && question.ordinal() != null) {
      pos = index("第" + question.ordinal() + "家");
    }
    if ((select && pos < 0) || pos >= old.ids().size()) {
      return clarify(f, "stale");
    }
    String selected =
        pos >= 0
            ? old.ids().get(pos)
            : replay || request != null || question != null ? old.selected() : null;
    if (question != null && selected == null) {
      if (old.ids().size() != 1) {
        return clarify(prior, "choose_shop");
      }
      selected = old.ids().getFirst();
    }
    NoteQuestion inspection =
        question == null
            ? null
            : replay
                ? question
                : question.resolve(
                    Objects.equals(selected, old.selected()) ? old.inspection() : null,
                    prefs,
                    period);
    Focus priorFocus = old.focus();
    boolean screen = "applicable".equals(f.text("voucherNeed"));
    boolean setScreen =
        screen
            && request != null
            && request.bill() != null
            && selected == null
            && old.ids().isEmpty();
    if (request != null && selected == null && old.ids().size() == 1) {
      selected = old.ids().getFirst();
    }
    if (request != null
        && selected == null
        && !setScreen
        && !request.mode().equals("listed")
        && !request.mode().equals("admission")) {
      return clarify(f, "target");
    }
    String target = selected;
    String mode =
        replay && priorFocus != null
            ? priorFocus.mode()
            : request == null || setScreen ? null : request.mode();
    Long bill =
        request != null && request.mode().equals("amount")
            ? null
            : request != null && request.bill() != null
                ? request.bill()
                : priorFocus != null
                        && Objects.equals(target, old.selected())
                        && (request != null || replay)
                    ? priorFocus.bill()
                    : screen && old.window() != null && request != null
                        ? old.window().screenBill()
                        : null;
    Long screenBill =
        screen
            ? (setScreen ? bill : old.window() == null ? null : old.window().screenBill())
            : null;
    boolean privateRead =
        mode != null && (mode.equals("mine") || mode.equals("use") || mode.equals("compare"));
    boolean profile =
        f.on("recommend")
            && f.on("personalize")
            && turn.grants().profile()
            && !"distance".equals(f.text("sort"));
    return tools.shopRead(
        user,
        release -> {
          sink.publish(Stage.SEARCHING, null);
          Long type = discovery.typeId(f.text("category"));
          if (type == null && f.text("category") != null) {
            return clarify(f, "category");
          }
          // 一轮只查询目标页，画像只读一次，不追查旧页或补齐下一页。
          String need = f.text("voucherNeed");
          boolean filter = need != null;
          Window last = old.window();
          int window = (bound || replay) && last != null && !setScreen ? last.number() : 1;
          int offset = (bound || replay) && last != null && !setScreen ? last.offset() : 0;
          if (next) {
            offset += old.ids().size();
            if (offset >= last.eligible().size()) {
              window++;
              offset = 0;
            }
          }
          if (previous) {
            offset -= f.size();
            if (offset < 0) {
              window--;
              offset = -1;
            }
          }
          Page current =
              find(user, type, f, at, profile, window, filter || !prefs.isEmpty() ? 20 : f.size());
          List<Long> candidates = current.items().stream().map(i -> Long.valueOf(i.id())).toList();
          sink.publish(Stage.CANDIDATES, candidates.size());
          if (target != null && !candidates.contains(Long.valueOf(target))) {
            return clarify(f, "stale");
          }
          boolean checking = filter || mode != null;
          List<Long> scope =
              !checking
                  ? List.of()
                  : filter || target == null ? candidates : List.of(Long.valueOf(target));
          Batch batch;
          if (scope.isEmpty()) {
            batch = new Batch(Map.of(), false);
          } else if (privateRead) {
            batch =
                tools.voucherRead(
                    user,
                    () -> {
                      sink.publish(Stage.CHECKING_VOUCHERS, scope.size());
                      return vouchers.batch(user, scope, bill, Long.valueOf(target));
                    });
          } else {
            sink.publish(Stage.CHECKING_VOUCHERS, scope.size());
            batch = vouchers.batch(user, scope, screenBill, (Long) null);
          }
          // 后续仅处理已读快照和远程笔记，不能占用门店或券的本地读取名额。
          release.run();
          List<Item> eligible =
              current.items().stream()
                  .filter(
                      item ->
                          !filter
                              || (screen
                                  ? batch.applicable(Long.valueOf(item.id()), screenBill)
                                  : matches(
                                      need,
                                      batch
                                          .byShop()
                                          .getOrDefault(Long.valueOf(item.id()), List.of()))))
                  .toList();
          List<String> base = eligible.stream().map(Item::id).toList();
          boolean retain = replay || select || inspection != null || request != null && !setScreen;
          if (retain
              && last != null
              && last.base() != null
              && !base.equals(last.base())
              && !batch.incomplete()) {
            return clarify(f, "stale");
          }
          if (!prefs.isEmpty() && !eligible.isEmpty()) {
            sink.publish(Stage.CHECKING_NOTES, eligible.size());
          }
          NoteReview.Result reviewed =
              prefs.isEmpty()
                  ? null
                  : notes.check(
                      new NoteReview.Query(
                          turn.requestId(),
                          deadline,
                          eligible,
                          prefs,
                          period,
                          f.text("sort"),
                          offset,
                          f.size(),
                          null,
                          retain || request != null,
                          old.review()));
          if (reviewed != null) {
            eligible = reviewed.items();
          }
          List<String> all = eligible.stream().map(Item::id).toList();
          if (previous && offset < 0) {
            offset = (Math.max(0, eligible.size() - 1) / f.size()) * f.size();
          }
          if (offset > eligible.size()) {
            return clarify(f, "stale");
          }
          if ((next || previous)
              && window == last.number()
              && (!Objects.equals(last.base(), base)
                  || (!prefs.isEmpty()
                      && !prefs.values().stream().allMatch("prefer"::equals)
                      && !last.eligible().equals(all)))) {
            return clarify(f, "stale");
          }
          int end = Math.min(eligible.size(), offset + f.size());
          List<Item> display = eligible.subList(offset, end);
          List<String> ids = all.subList(offset, end);
          if (retain && (current.changed() || !ids.equals(old.ids()))) {
            if (batch.incomplete()) {
              return new View(
                  f,
                  Listing.missing("stale"),
                  List.of(),
                  "partial",
                  "核券不完整，请重新查询名单。",
                  new Coverage("page", scope.size(), 0, 0, current.hasMore()),
                  null,
                  null);
            }
            return clarify(f, "stale");
          }
          if ((next || previous) && ids.stream().anyMatch(old.ids()::contains)) {
            return clarify(f, "stale");
          }
          String version = retain ? old.version() : turn.requestId();
          boolean more = current.hasMore() || end < eligible.size();
          Map<String, String> shown = new java.util.LinkedHashMap<>();
          if (!batch.incomplete()) {
            for (String id : ids) {
              var visible = batch.byShop().get(Long.valueOf(id));
              if (visible != null && !visible.isEmpty()) {
                shown.put(id, offerDigest(visible));
              }
            }
          }
          Window w = new Window(window, offset, all, screenBill, shown, base);
          NoteReview.Result single = null;
          if (inspection != null) {
            Item item = display.get(ids.indexOf(target));
            if (question.name() != null && !question.name().equals(item.name())) {
              return clarify(f, "choose_shop");
            }
            Map<String, String> topics =
                inspection.feature() == null ? prefs : Map.of(inspection.feature(), "prefer");
            sink.publish(Stage.CHECKING_NOTES, 1);
            single =
                notes.check(
                    new NoteReview.Query(
                        turn.requestId(),
                        deadline,
                        List.of(item),
                        topics,
                        inspection.period(),
                        null,
                        0,
                        1,
                        target,
                        replay,
                        old.single()));
          }
          NoteReview.Result visible = single != null ? single : mode == null ? reviewed : null;
          List<Card> cards =
              display.stream()
                  .map(
                      i -> {
                        List<Offer> offers = batch.byShop().get(Long.valueOf(i.id()));
                        return Card.from(
                            i,
                            batch.incomplete() && offers != null && offers.isEmpty()
                                ? null
                                : offers,
                            visible == null ? null : visible.byShop().get(i.id()));
                      })
                  .toList();
          Coverage coverage =
              checking
                  ? new Coverage(
                      filter ? "page" : "shortlist",
                      scope.size(),
                      batch.incomplete() ? 0 : scope.size(),
                      filter
                          ? base.size()
                          : (int)
                              batch.byShop().values().stream()
                                  .filter(
                                      o ->
                                          matches(
                                              "admission".equals(mode) ? "orderable" : "listed", o))
                                  .count(),
                      more)
                  : null;
          Focus focus = null;
          String best = null;
          String text;
          String status = "ok";
          if (mode != null && target != null) {
            List<Offer> offers = batch.byShop().getOrDefault(Long.valueOf(target), List.of());
            String chosen = null;
            if (mode.equals("buy")) {
              if (last == null
                  || last.shown() == null
                  || !shown.containsKey(target)
                  || !Objects.equals(last.shown().get(target), shown.get(target))) {
                return clarify(f, "offer_stale");
              }
              if (replay) {
                chosen = priorFocus.selectedId();
              } else {
                int index = request.offer() - 1;
                if (index < 0 || index >= offers.size()) {
                  return clarify(f, "offer_stale");
                }
                chosen = offers.get(index).id();
              }
            }
            var answer =
                VoucherConversation.explain(mode, bill, offers, batch.incomplete(), chosen);
            text = answer.text();
            status = answer.status();
            best = answer.bestId();
            focus = answer.focus();
          } else if (mode != null) {
            var answer =
                VoucherConversation.explain(
                    mode,
                    null,
                    cards.stream()
                        .map(Card::vouchers)
                        .filter(Objects::nonNull)
                        .flatMap(List::stream)
                        .toList(),
                    batch.incomplete(),
                    null);
            text = answer.text();
            status = answer.status();
            focus = answer.focus();
          } else if (target != null) {
            int n = ids.indexOf(target);
            Card card = cards.get(n);
            text =
                "第"
                    + (n + 1)
                    + "家是"
                    + card.name()
                    + "。"
                    + (card.address() == null ? "地址待确认。" : card.address() + "。");
          } else if (screen && screenBill == null) {
            text = "需要整单金额才能判断这顿能用哪些券，请输入“整单250元”这样的金额。";
            status = "clarify";
          } else if (cards.isEmpty()) {
            text =
                reviewed != null
                    ? "本页暂未确认有符合全部条件的门店。"
                    : more ? "本页没有匹配的门店，可以继续翻页。" : "按当前条件没有找到匹配的门店。";
            status = more ? "partial" : "empty";
          } else {
            text = "第" + page + "页，共展示" + cards.size() + "家。";
          }
          boolean uncertain =
              batch.incomplete()
                  || filter
                      && batch.byShop().values().stream()
                          .flatMap(List::stream)
                          .anyMatch(
                              o ->
                                  "orderable".equals(need) && "unknown".equals(o.admission())
                                      || screen
                                          && (o.rulesVersion() == null
                                              || "unknown".equals(o.admission())));
          if (filter && mode == null && (!screen || screenBill != null)) {
            if (uncertain && cards.isEmpty()) {
              text = "本页没有已确认符合券条件的门店。";
            }
            text += filterMessage(need);
          }
          if (current.personalized()) {
            text += "已参考授权的品类偏好。";
          } else if (f.on("personalize")) {
            text += "本轮未使用个人偏好。";
          }
          boolean pending = visible != null && visible.pending();
          if (visible != null) {
            text += visible.summary();
          }
          if (pending) {
            text += "环境偏好待核验。";
          }
          if (current.changed()) {
            text += "部分门店信息已变化，已移除。";
          }
          if (uncertain && filter) {
            text += "部分券条件无法核实。";
          }
          if ((uncertain
                  || pending
                  || current.changed()
                  || visible != null && visible.coverage().degraded())
              && !status.equals("refused")
              && !status.equals("clarify")) {
            status = "partial";
          }
          Listing list =
              new Listing(
                  version,
                  page,
                  ids,
                  more,
                  target,
                  null,
                  w,
                  focus,
                  period,
                  inspection,
                  reviewed == null ? null : reviewed.references(),
                  single == null ? null : single.references());
          return new View(
              f,
              list,
              cards,
              status,
              text,
              coverage,
              best,
              visible == null ? null : visible.coverage());
        });
  }

  private static boolean matches(String need, List<Offer> offers) {
    return switch (need) {
      case "listed" -> !offers.isEmpty();
      case "orderable" ->
          offers.stream().anyMatch(o -> o.kind().equals("timed") && o.admission().equals("open"));
      case "applicable" -> offers.stream().anyMatch(o -> o.applicability().equals("yes"));
      default -> false;
    };
  }

  private Page find(
      String user, Long type, Filters f, Location at, boolean profile, int page, int size) {
    Integer price = f.number("maxPrice");
    Query query =
        new Query(
            type,
            f.text("keyword"),
            f.text("area"),
            price == null ? null : price.longValue(),
            f.number("minScore"),
            at == null ? null : f.number("radiusMeters") == null ? 5000 : f.number("radiusMeters"),
            f.text("sort"),
            at == null ? null : at.x(),
            at == null ? null : at.y(),
            f.on("recommend"),
            profile,
            page,
            size);
    return discovery.find(Long.parseLong(user), query);
  }

  private static String filterMessage(String need) {
    return switch (need) {
      case "listed" -> "已按在售券筛选，个人资格以原页面为准。";
      case "orderable" -> "只列出已确认限时券入口开放的门店，不保证抢到。";
      default -> "只按已核实的当餐单券规则筛选，个人资格以原页面为准。";
    };
  }
}
