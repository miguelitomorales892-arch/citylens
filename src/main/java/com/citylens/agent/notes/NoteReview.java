package com.citylens.agent.notes;

import com.citylens.agent.client.NoteClient;
import com.citylens.agent.client.NoteClient.Batch;
import com.citylens.agent.client.NoteClient.Candidate;
import com.citylens.agent.client.NoteClient.Fragment;
import com.citylens.agent.client.NoteClient.Shop;
import com.citylens.agent.notes.NoteSnapshot.Excerpt;
import com.citylens.agent.tools.ShopDiscovery.Item;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 按批次回读当前来源的原文。检索命中不代表支持，查无命中也不能推断设施不存在。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class NoteReview {
  private final NoteClient client;
  private final NoteSnapshot snapshot;
  private final String index;
  private final String scopeVersion;
  private final NoteRegistry registry;

  @Autowired
  NoteReview(
      NoteClient client,
      @Value("${citylens.agent.v2.index-version:i6}") String index,
      NoteRegistry registry,
      @Value("${citylens.agent.note-delta-enabled:false}") boolean delta) {
    this(client, new NoteSnapshot(), index, delta ? registry : null);
  }

  public NoteReview(
      NoteClient client, @Value("${citylens.agent.v2.index-version:i6}") String index) {
    this(client, new NoteSnapshot(), index);
  }

  NoteReview(NoteClient client, NoteSnapshot snapshot, String index) {
    this(client, snapshot, index, null);
  }

  private NoteReview(
      NoteClient client, NoteSnapshot snapshot, String index, NoteRegistry registry) {
    this.client = client;
    this.snapshot = snapshot;
    this.registry = registry;
    this.index = registry == null ? ("i5".equals(index) ? "i5" : "i6") : "i14";
    this.scopeVersion =
        registry == null ? NoteSnapshot.VERSION : registry.daily() ? "daily14" : "delta14";
  }

  public record Citation(
      String noteId,
      String shopId,
      int segment,
      String version,
      String text,
      String level,
      String period) {}

  public record Evidence(String feature, String period, String verdict, List<Citation> citations) {}

  public record Coverage(
      String snapshotVersion,
      String indexVersion,
      String date,
      String scope,
      int planned,
      int checked,
      int eligible,
      String method,
      boolean degraded) {}

  /** 回执只记候选定位。禁止缓存正文、判断结果或客户端指定的链接。 */
  public record References(String snapshotVersion, String indexVersion, Batch batch) {}

  public record Result(
      List<Item> items,
      Map<String, List<Evidence>> byShop,
      Coverage coverage,
      References references,
      boolean pending) {
    public String summary() {
      if (coverage == null) {
        return "";
      }
      String text =
          switch (coverage.snapshotVersion()) {
            case "daily14" -> "依据作者授权的站内笔记，";
            case "delta14" -> "依据合成增量笔记，";
            default -> "依据 " + coverage.date() + " 合成笔记快照，";
          };
      String mode =
          switch (coverage.scope()) {
            case "prefer" -> "优先核对前三家，";
            case "required" -> "仅列出有明确依据的门店，";
            case "selected" -> "仅复核所选门店，";
            default -> "按本页候选核验，";
          };
      text += mode + "已核对 " + coverage.checked() + "/" + coverage.planned() + " 家。";
      if (coverage.scope().equals("selected")) {
        for (var findings : byShop.values()) {
          for (Evidence finding : findings) {
            String explanation =
                switch (finding.verdict()) {
                  case "supported" -> "有笔记支持。";
                  case "contradicted" -> "有相反描述。";
                  case "conflict" -> "评价不一致，请对照各条原文与时段。";
                  case "incomplete" -> "未核验完，暂时无法确认。";
                  default -> "缺少适用原文，暂时无法确认。";
                };
            text += finding.period() + "的" + label(finding.feature()) + "情况" + explanation;
          }
        }
      }
      if (byShop.values().stream()
          .flatMap(List::stream)
          .anyMatch(e -> "privateRoom".equals(e.feature()))) {
        text += "包厢记录仅反映设施，无法确认实时空位。";
      }
      if (coverage.degraded()) {
        text += "检索或证据整理已降级，仅供参考。";
      }
      return text;
    }
  }

  /** 对一次候选窗口或者一次指定单店的核对。回查只允许读上轮定位并按当前权限重验。 */
  public record Query(
      String requestId,
      long deadline,
      List<Item> eligible,
      Map<String, String> preferences,
      String period,
      String sort,
      int offset,
      int limit,
      String selected,
      boolean replay,
      References saved) {}

  public Result check(Query query) {
    Map<String, String> prefs = query.preferences();
    var shops = query.eligible().stream().map(Item::id).toList();
    if (prefs.isEmpty()) {
      return new Result(query.eligible(), Map.of(), null, null, false);
    }
    String scope =
        query.selected() != null
            ? "selected"
            : prefs.containsValue("required")
                ? "required"
                : prefs.containsValue("priority") ? "priority" : "prefer";
    int offset =
        query.offset() < 0
            ? Math.max(0, (shops.size() - 1) / query.limit()) * query.limit()
            : query.offset();
    List<String> planned =
        switch (scope) {
          case "selected" -> List.of(query.selected());
          case "prefer" -> shops.stream().skip(offset).limit(3).toList();
          default -> shops;
        };
    List<String> features = prefs.keySet().stream().sorted().toList();
    String terms = features.stream().map(NoteReview::label).collect(Collectors.joining(" "));
    // 无对应时段时仍可核对包厢等静态设施，环境证据须在本地严格匹配，绝不跨时段引用。
    String phrase =
        NoteQuestion.ANY.equals(query.period()) || "时段待核验".equals(query.period())
            ? terms
            : query.period() + terms;
    Batch batch = retrieve(query, planned, phrase);
    List<Candidate> keys = batch.shops().stream().flatMap(s -> s.candidates().stream()).toList();
    boolean degraded = batch.degraded();
    if (registry == null
        && !query.replay()
        && query.selected() != null
        && !batch.shops().isEmpty()) {
      var originals = snapshot.read(keys);
      List<Evidence> proofs = verify(batch.shops().getFirst(), originals, features, query.period());
      // 单店可请证据接口交叉核对一次。原文在核对前失效时不发送任何正文。
      if (!snapshot.read(keys).equals(originals)) {
        degraded = true;
      } else {
        degraded |= !crossCheck(query, proofs);
      }
    }
    // 绝不复用交给整理器时的原文。撤回后不展示，也不继续用于排序或硬条件。
    var current = registry == null ? snapshot.read(keys) : registry.read(keys);
    // 快照撤回只减少已核验数。增量回读无法区分撤权与读取失败，缺项时同时提示降级。
    degraded |= registry != null && current.size() != keys.size();
    var results = new LinkedHashMap<String, List<Evidence>>();
    int checked = 0;
    for (Shop row : batch.shops()) {
      List<Evidence> evidence = verify(row, current, features, query.period());
      if (evidence.stream().noneMatch(e -> e.verdict().equals("incomplete"))) {
        checked++;
      }
      results.put(row.shopId(), evidence);
    }
    if (scope.equals("prefer")) {
      for (String shop : shops) {
        results.putIfAbsent(shop, incomplete(features, query.period()));
      }
    }
    boolean pending =
        checked < planned.size()
            || results.values().stream()
                .flatMap(List::stream)
                .anyMatch(e -> !Set.of("supported", "contradicted").contains(e.verdict()));
    Coverage coverage =
        new Coverage(
            scopeVersion,
            index,
            registry == null
                ? NoteSnapshot.DATE
                : java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString(),
            scope,
            planned.size(),
            checked,
            scope.equals("selected") ? 1 : shops.size(),
            batch.method(),
            degraded);
    var refs =
        new References(scopeVersion, index, new Batch(batch.shops(), batch.method(), degraded));
    return new Result(
        rank(query, results, scope, offset), Map.copyOf(results), coverage, refs, pending);
  }

  private Batch retrieve(Query request, List<String> planned, String phrase) {
    if (planned.isEmpty()) {
      return new Batch(List.of(), "none", false);
    }
    if (request.replay()) {
      References prior = request.saved();
      if (prior != null
          && scopeVersion.equals(prior.snapshotVersion())
          && index.equals(prior.indexVersion())
          && planned.equals(prior.batch().shops().stream().map(Shop::shopId).toList())) {
        return prior.batch();
      }
    } else {
      try {
        // 内网检索沿用增量协议。Java 回执区分日常和合成来源，禁止跨来源重放。
        return client.retrieve(
            request.requestId(),
            registry == null ? scopeVersion : "delta14",
            index,
            phrase,
            planned,
            request.deadline());
      } catch (RuntimeException unavailable) {
        // 下游不可用不影响已核实的门店、券和本人查询。
      }
    }
    return new Batch(
        planned.stream().map(id -> new Shop(id, "failed", List.of())).toList(), "none", true);
  }

  private boolean crossCheck(Query query, List<Evidence> verified) {
    for (Evidence proof : verified) {
      if (proof.citations().isEmpty()
          || !Set.of("quiet", "privateRoom").contains(proof.feature())) {
        continue;
      }
      var fragments = new ArrayList<Fragment>();
      for (var citation : proof.citations()) {
        fragments.add(new Fragment("f" + (fragments.size() + 1), citation.text()));
      }
      try {
        return client.evidence(
            query.requestId(), proof.feature(), fragments, proof.verdict(), query.deadline());
      } catch (RuntimeException unavailable) {
        return false;
      }
    }
    return true;
  }

  private static List<Evidence> incomplete(List<String> features, String period) {
    return features.stream()
        .map(f -> new Evidence(f, time(f, period), "incomplete", List.of()))
        .toList();
  }

  private static List<Evidence> verify(
      Shop row, Map<Candidate, Excerpt> approved, List<String> features, String period) {
    if (!Set.of("matched", "empty").contains(row.status())) {
      return incomplete(features, period);
    }
    List<Excerpt> valid = new ArrayList<>();
    for (var candidate : row.candidates()) {
      var text = approved.get(candidate);
      if (text == null || !row.shopId().equals(text.shopId())) {
        return incomplete(features, period);
      }
      valid.add(text);
    }
    return features.stream().map(f -> classify(f, time(f, period), valid)).toList();
  }

  private static String time(String feature, String period) {
    return Set.of("privateRoom", "socket").contains(feature) ? NoteQuestion.ANY : period;
  }

  private static String label(String feature) {
    return switch (feature) {
      case "quiet" -> "安静";
      case "privateRoom" -> "包厢";
      case "socket" -> "插座";
      case "music" -> "驻唱";
      default -> throw new IllegalArgumentException();
    };
  }

  private static Evidence classify(String feature, String when, List<Excerpt> sources) {
    var citations = new ArrayList<Citation>();
    boolean support = false;
    boolean against = false;
    for (var source : sources) {
      String period = NoteQuestion.time(source.text());
      if (!when.equals(NoteQuestion.ANY) && !period.contains(when)) {
        continue;
      }
      String phrase =
          period.equals(NoteQuestion.ANY)
              ? source.text()
              : source.text().replace("晚上", "晚餐").substring(period.length());
      // 只去掉一句陈述末尾的标点，疑问、转述和多句组合仍按未知处理。
      String level = direction(feature, phrase.replaceFirst("[。！]$", ""));
      if (level == null) {
        continue;
      }
      support |= level.equals("for");
      against |= level.equals("against");
      citations.add(
          new Citation(
              source.noteId(),
              source.shopId(),
              source.segment(),
              source.version(),
              source.text(),
              level,
              period));
    }
    String verdict =
        support ? (against ? "conflict" : "supported") : against ? "contradicted" : "unknown";
    return new Evidence(feature, when, verdict, List.copyOf(citations));
  }

  // 首版只解释审核过的完整句式，拒绝指令、转述、否定歧义和跨设施推断。
  private static String direction(String feature, String phrase) {
    return switch (feature) {
      case "quiet" ->
          switch (phrase) {
            case "很安静", "很清静", "说话不用提高音量" -> "for";
            case "很吵闹", "很吵", "很嘈杂" -> "against";
            default -> null;
          };
      case "privateRoom" ->
          switch (phrase) {
            case "店内有独立包厢", "有包厢", "有独立包间" -> "for";
            case "没有包厢", "没有包间" -> "against";
            default -> null;
          };
      case "socket" -> phrase.equals("有插座") ? "for" : null;
      case "music" -> phrase.equals("有驻唱") ? "for" : null;
      default -> null;
    };
  }

  private static List<Item> rank(
      Query request, Map<String, List<Evidence>> results, String scope, int start) {
    if (scope.equals("selected")) {
      return request.eligible();
    }
    var prefs = request.preferences();
    var items = new ArrayList<Item>();
    for (Item item : request.eligible()) {
      boolean pass =
          results.get(item.id()).stream()
              .noneMatch(
                  e ->
                      "required".equals(prefs.get(e.feature()))
                          && !"supported".equals(e.verdict()));
      if (pass) {
        items.add(item);
      }
    }
    Comparator<Item> compare =
        Comparator.comparingInt(
            item ->
                -results.get(item.id()).stream()
                    .filter(e -> e.verdict().equals("supported"))
                    .mapToInt(e -> prefs.get(e.feature()).equals("priority") ? 10 : 1)
                    .sum());
    // 显式排序为第一优先级，只在并列时调整。稳定排序保留原店铺查询和画像的先后顺序。
    compare =
        switch (Objects.toString(request.sort(), "default")) {
          case "distance" ->
              Comparator.comparing(Item::distance, Comparator.nullsLast(Double::compareTo))
                  .thenComparing(compare);
          case "score" ->
              Comparator.comparing(Item::score, Comparator.nullsLast(Comparator.reverseOrder()))
                  .thenComparing(compare);
          case "price" ->
              Comparator.comparing(Item::avgPrice, Comparator.nullsLast(Long::compareTo))
                  .thenComparing(compare);
          default -> compare;
        };
    if (scope.equals("prefer")) {
      // 用户指定展示一两家时也不把未展示候选跨页搬动。
      if (start < items.size()) {
        items
            .subList(start, Math.min(items.size(), start + Math.min(3, request.limit())))
            .sort(compare);
      }
    } else {
      items.sort(compare);
    }
    return List.copyOf(items);
  }
}
