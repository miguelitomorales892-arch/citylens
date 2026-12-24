import { coordinates, ShopMap } from "../shop-map.js";
import { GuideVouchers, validId, vouchersFor, voucherSummary, yuan } from "./vouchers.js";

const orders = { distance: "距离优先", score: "评分优先", price: "低价优先" };
const scenes = { dinner: "用餐", chat: "聊天", work: "办公", group: "多人聚餐" };
const days = { today: "今天", tomorrow: "明天", special: "特殊日期" };
const facilities = { socket: "插座", wifi: "Wi-Fi", both: "插座和 Wi-Fi" };

function distance(meters) {
  if (!Number.isFinite(meters) || meters < 0) return "";
  return meters < 1000 ? Math.round(meters) + " 米" : (meters / 1000).toFixed(1) + " 公里";
}

// 仅显示 Java 本轮确认的条件。画像偏好属于请求，不能据此断言实际使用了画像。
function filters(value = {}) {
  const { category, keyword, area, minScore, maxPrice, radiusMeters, sort, recommend } = value;
  const tags = [category, keyword, area].filter(s => typeof s === "string" && s.trim());
  if (Number.isFinite(maxPrice)) tags.push("人均 ≤ " + maxPrice + " 元" + (value.lockPrice ? " · 已锁定" : ""));
  if (Number.isFinite(minScore)) tags.push("评分 ≥ " + (minScore / 10).toFixed(1));
  if (Number.isFinite(radiusMeters)) tags.push(radiusMeters + " 米内" + (value.lockRadius ? " · 已锁定" : ""));
  if (Object.hasOwn(orders, sort)) tags.push(orders[sort]);
  else if (recommend) tags.push("推荐排序");
  const hasTime = typeof value.visitTime === "string" && /^(?:[01]\d|2[0-3]):[0-5]\d$/.test(value.visitTime);
  if (Object.hasOwn(scenes, value.scene)) {
    let label = scenes[value.scene];
    if (value.scene === "chat" && value.preferences?.quiet) label = "安静聊天";
    if (value.scene === "dinner" && hasTime && value.visitTime >= "17:00") label = "晚间用餐";
    tags.push(label);
  }
  if (hasTime) {
    const day = Object.hasOwn(days, value.visitDay) ? days[value.visitDay] + " " : "";
    tags.push(day + value.visitTime);
  }
  if (Object.hasOwn(facilities, value.facility)) {
    tags.push((value.facilityRequired ? "要求有" : "想了解") + facilities[value.facility]);
  }
  return tags;
}

// 只在可确认的空结果上提供单项选择。不可用的建议不能影响原答复、地图或页码。
function alternatives(data) {
  const { alternatives: options, filters: f, listVersion, page, hasMore, status } = data;
  if (!Array.isArray(options) || !options.length || options.length > 2 || !f || !listVersion
      || page !== 1 || hasMore !== false || status !== "empty" || data.cards?.length
      || data.notes?.degraded || data.notes?.eligible || data.coverage?.planned || data.coverage?.hasMorePages
      || ((f.radiusMeters || f.sort === "distance") && data.grants?.location !== true)) return [];
  const choices = [];
  for (const option of options) {
    const { field, value, label } = option ?? {};
    const radius = field === "radiusMeters";
    if ((!radius && field !== "maxPrice") || (radius ? f.lockRadius : f.lockPrice)
        || choices.some(item => item.field === field)
        || !Number.isInteger(f[field]) || f[field] < (radius ? 1 : 0)
        || !Number.isInteger(value) || value <= f[field] || value > (radius ? 5000 : 99999)
        || typeof label !== "string" || !label.trim()) return [];
    choices.push({ field, label: label.trim() });
  }
  return choices;
}

function pending({ voucherNeed, preferences } = {}, verified, notes) {
  const items = [];
  if (voucherNeed && !verified) items.push("优惠券");
  if (!notes && preferences?.quiet) items.push("安静程度");
  if (!notes && preferences?.privateRoom) items.push("包厢");
  return items.join("、");
}

const features = { quiet: "安静", privateRoom: "包厢", socket: "插座", music: "驻唱", reading: "适合看书" };
const verdicts = {
  supported: "有笔记支持", contradicted: "有相反评价", conflict: "评价有分歧",
  unknown: "暂无依据", incomplete: "尚未核实",
};
const scopes = { prefer: "一般偏好", priority: "优先考虑", required: "必须满足", selected: "指定门店" };
const methods = { keyword: "关键词检索", hybrid: "混合检索", vector: "向量检索", none: "检索未完成" };

function period(value) {
  if (value === "不限时段") return [];
  const match = typeof value === "string" && value.match(/^(工作日|周末)?(晚餐|晚上|午餐|下午)?$/);
  if (!match || !value) throw Error("Invalid period");
  return [match[1], match[2] === "晚上" ? "晚餐" : match[2]];
}

// 每条摘录只绑定本店、本次快照和确定的原文版本。严禁把笔记中的内容用作地址或指令。
function evidenceFor(card, notes, selected, source) {
  const entries = card.evidence ?? [];
  if (!Array.isArray(entries) || entries.length > 4 || (entries.length && (!notes
      || (notes.scope === "selected" && String(card.shopId) !== String(selected))))) {
    throw Error("Invalid evidence");
  }
  const seen = new Set();
  return entries.map(({ feature, period: time, verdict, citations = [] }) => {
    if (!Object.hasOwn(features, feature) || !Object.hasOwn(verdicts, verdict) || seen.has(feature)
        || !Array.isArray(citations) || citations.length > 5) throw Error("Invalid feature");
    seen.add(feature);
    // 未覆盖的凌晨等时段只能标注未知，不允许挪用其他时间的证据。
    const unverified = time === "时段待核验";
    if (unverified && (citations.length || !["unknown", "incomplete"].includes(verdict))) {
      throw Error("Unexpected evidence outside the requested hours");
    }
    const requested = unverified ? [] : period(time);
    const ids = new Set();
    const quotes = citations.map(c => {
      const actual = period(c.period);
      if (!validId(c.noteId) || !validId(c.version) || !Number.isSafeInteger(c.segment) || c.segment < 0
          || !validId(c.shopId) || String(c.shopId) !== String(card.shopId) || ids.has(String(c.noteId))
          || !["for", "against"].includes(c.level) || typeof c.text !== "string" || !c.text.trim()
          || requested.some((field, i) => field && actual[i] !== field)) throw Error("Invalid citation");
      ids.add(String(c.noteId));
      const key = JSON.stringify([notes.snapshotVersion, notes.indexVersion, notes.date, String(c.shopId), feature,
        String(c.noteId), String(c.version), c.segment]);
      return { id: String(c.noteId), key, open: key === source, time: c.period, text: c.text, segment: c.segment,
        level: c.level === "for" ? "支持" : "反面" };
    });
    const positive = citations.some(c => c.level === "for");
    const negative = citations.some(c => c.level === "against");
    if (positive !== ["supported", "conflict"].includes(verdict)
        || negative !== ["contradicted", "conflict"].includes(verdict)) throw Error("Inconsistent citations");
    return { feature, name: features[feature], time, verdict, label: verdicts[verdict], quotes };
  });
}

function noteSummary(data) {
  if (data.notes == null) return null;
  const { snapshotVersion, indexVersion, date, planned, checked, eligible, scope, method, degraded } = data.notes;
  if (![snapshotVersion, indexVersion].every(v => typeof v === "string" && v.trim())
      || typeof date !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(date)
      || !Number.isFinite(Date.parse(date)) || new Date(date).toISOString().slice(0, 10) !== date
      || ![planned, checked, eligible].every(n => Number.isInteger(n) && n >= 0 && n <= 20)
      || checked > planned || planned > eligible || !Object.hasOwn(scopes, scope)
      || !Object.hasOwn(methods, method) || (checked < planned && data.status === "ok")) {
    throw Error("Invalid notes coverage");
  }
  const label = scope === "prefer" && planned === 3 ? "先查前三家" : scopes[scope];
  const daily = snapshotVersion === "daily14" && indexVersion === "i14";
  return { date, label, daily, delta: snapshotVersion === "delta14", progress: checked + "/" + planned, eligible,
    method: methods[method], degraded: degraded === true, unfinished: checked < planned };
}

function toRow(card) {
  if (!validId(card?.shopId) || typeof card.name !== "string" || !card.name.trim()) {
    throw Error("Invalid shop");
  }
  const { shopId, name, x, y, scoreTenths, avgPriceYuan, distanceMeters, area, address, reason } = card;
  const place = [area, address].filter(s => typeof s === "string" && s.trim()).join(" ");
  return {
    id: String(shopId), name: name.trim(), x, y, mapped: !!coordinates(card),
    score: Number.isInteger(scoreTenths) && scoreTenths >= 0 && scoreTenths <= 50
      ? (scoreTenths / 10).toFixed(1) : "",
    price: Number.isFinite(avgPriceYuan) && avgPriceYuan >= 0 ? avgPriceYuan : null,
    distance: distance(distanceMeters), address: place, reason: typeof reason === "string" ? reason : "",
    hours: typeof card.hours === "string" ? card.hours.trim() : "", vouchers: vouchersFor(card),
  };
}

// 对照结果只引用已有卡片。门店、券或笔记对不上时隐藏本次对照，保留仍有效的原名单和地图。
function readComparison(data, rows) {
  const result = data.comparison;
  if (!result || !Array.isArray(result.rows) || result.rows.length < 2 || result.rows.length > 3
      || typeof result.summary !== "string" || !result.summary.trim()
      || (result.people != null && (!Number.isSafeInteger(result.people) || result.people < 1))
      || (result.billCents != null && result.billCents <= 0)) return null;
  const seen = new Set();
  const offers = new Set();
  const noteOwners = new Map();
  function checkSources(shopId, evidence) {
    for (const item of evidence) {
      for (const { id } of item.quotes) {
        if (noteOwners.has(id) && noteOwners.get(id) !== shopId) throw Error("Mixed comparison sources");
        noteOwners.set(id, shopId);
      }
    }
  }
  for (const shop of rows) checkSources(shop.id, shop.evidence);
  const bill = yuan(result.billCents);
  const notes = noteSummary({ notes: result.notes, status: data.status });
  const compared = result.rows.map(row => {
    const { shopId, ordinal, estimatedCents, offer, discount } = row;
    const shop = rows[ordinal - 1];
    if (!Number.isInteger(ordinal) || !shop || !validId(shopId) || shop.id !== String(shopId)
        || seen.has(ordinal) || (estimatedCents != null && !result.people)) throw Error("Invalid comparison");
    seen.add(ordinal);
    let voucher = null;
    if (offer != null) {
      if (!bill || offer.admission !== "open" || offer.applicability !== "yes" || offer.ownership !== "unchecked"
          || offers.has(String(offer.id))) throw Error("Invalid comparison offer");
      [voucher] = vouchersFor({ shopId, vouchers: [offer] });
      if (!voucher.version || !voucher.time || !voucher.price || !voucher.topUp || !voucher.spend
          || rows.some(r => r.id !== shop.id && r.vouchers?.some(v => v.id === voucher.id))) {
        throw Error("Unverified comparison offer");
      }
      offers.add(voucher.id);
    }
    const evidence = evidenceFor(row, result.notes);
    checkSources(shop.id, evidence);
    return { ordinal, shop, estimate: yuan(estimatedCents), offer: voucher,
      discount: typeof discount === "string" ? discount : "", evidence };
  });
  return { rows: compared, notes, bill, people: result.people,
    summary: data.text?.includes(result.summary) ? "" : result.summary };
}

export function readShops(data, source) {
  const cards = data.cards ?? [];
  if (!Array.isArray(cards)) throw Error("Invalid cards");
  const list = cards.some(card => card?.shopId != null);
  if (!list && !data.filters && !data.listVersion && !data.notes) return null;
  const { listVersion, selectedShopId, page = 1, hasMore } = data;
  // 代买请求只显示 Java 确认过的引用及原页入口，不执行任何交易。
  const redirect = data.status === "refused" && data.selectedVoucherId != null;
  const noOffers = data.status === "empty" && data.coverage
    && cards.some(card => Array.isArray(card?.vouchers) && !card.vouchers.length);
  const needsBill = data.status === "clarify" && selectedShopId != null && data.coverage
    && cards.some(card => card?.shopId === selectedShopId && card.vouchers?.length);
  const rows = ["ok", "partial"].includes(data.status) || redirect || needsBill || noOffers ? cards.map(toRow) : [];
  if (rows.length > 20 || !Number.isInteger(page) || page < 1 || new Set(rows.map(r => r.id)).size !== rows.length
      || ((rows.length || hasMore || listVersion != null) && (typeof listVersion !== "string" || !listVersion.trim()))
      || (rows.length && selectedShopId != null && (!validId(selectedShopId)
        || !rows.some(row => row.id === String(selectedShopId))))) {
    throw Error("Invalid list");
  }
  const tags = filters(data.filters ?? {});
  const notes = noteSummary(data);
  const required = Object.keys(data.filters?.preferences ?? {}).filter(key => data.filters.preferences[key] === "required");
  if (data.filters?.facilityRequired) required.push(data.filters.facility);
  rows.forEach((row, i) => {
    if (data.comparison && data.grants?.location !== true) row.distance = "";
    row.evidence = evidenceFor(cards[i], data.notes, selectedShopId, source);
    // 硬条件缺少正面依据时整份名单失效，不能在浏览器删一行后改变引用序号。
    if (data.notes?.scope === "required") {
      const supported = row.evidence.filter(item => item.verdict === "supported");
      if (!supported.length || required.some(key => !supported.some(item => item.feature === key))) {
        throw Error("Unverified required feature");
      }
    }
  });
  if (source && (data.notes?.scope !== "selected"
      || !rows.some(row => row.evidence.some(e => e.quotes.some(q => q.open))))) return null;
  const need = data.filters?.voucherNeed;
  const labels = { listed: "有在售券", orderable: "限时券入口开放", applicable: "当餐适用" };
  const verified = !!data.coverage && Object.hasOwn(labels, need) && rows.length > 0
    && cards.every(card => card.vouchers?.some(v => need === "listed"
      || (need === "orderable" && v.kind === "timed" && v.admission === "open")
      || (need === "applicable" && v.applicability === "yes")));
  if (verified) tags.push(labels[need]);
  const comparisonEnabled = data.comparisonEnabled === true && rows.length >= 2
    && ["ok", "partial"].includes(data.status);
  let comparison = null;
  if (comparisonEnabled && data.comparison != null) {
    try {
      comparison = readComparison(data, rows);
    } catch {
      // 不兼容的可选结果不能影响翻页、看地图或单店核验。
    }
  }
  return {
    rows, tags, notes, pending: pending(data.filters ?? {}, verified, notes), ...voucherSummary(data, rows),
    comparisonEnabled, comparison, invalidComparison: data.comparison != null && !comparison,
    clientTurnId: data.clientTurnId, listVersion, page, hasMore: hasMore === true, alternatives: alternatives(data),
    selected: selectedShopId == null ? "" : String(selectedShopId),
  };
}

// 复用原地图的挂载、缩放、聚合、选点和销毁。对话只有一份编号卡片，
// 不渲染原页面自己的定位、收藏或第二套卡片，避免绕过对话授权。
const GuideMap = {
  extends: ShopMap,
  template: `
    <section class="place-stage" aria-label="门店地图">
      <div ref="canvas" class="place-canvas" aria-label="门店分布，可用方向键平移，加减键缩放"></div>
      <div v-if="failed" class="place-unavailable" role="status">地图暂时无法加载，仍可查看门店卡片</div>
      <div v-else class="place-controls" aria-label="地图操作">
        <button type="button" aria-label="显示全部标记" @click="overview">
          <svg viewBox="0 0 24 24" aria-hidden="true">
            <path d="M3 8V3h5m8 0h5v5m0 8v5h-5m-8 0H3v-5"/><circle cx="12" cy="12" r="3"/>
          </svg>
        </button>
        <button type="button" aria-label="放大地图" :disabled="atMaxZoom" @click="zoom(1)">
          <i class="el-icon-plus" aria-hidden="true"></i>
        </button>
        <button type="button" aria-label="缩小地图" :disabled="atMinZoom" @click="zoom(-1)">
          <i class="el-icon-minus" aria-hidden="true"></i>
        </button>
      </div>
    </section>`,
};

const GuideEvidence = {
  props: { item: Object, number: Number, reviewable: Boolean },
  template: `
    <article class="cl-guide-evidence" :data-verdict="item.verdict">
      <div><b>{{ item.name }} · {{ item.time }}</b><span>{{ item.label }}</span></div>
      <blockquote v-for="cite in item.quotes" :key="cite.key"
        :id="cite.open ? 'cl-guide-source' : null" :tabindex="cite.open ? -1 : null">
        <p>{{ cite.level }} · {{ cite.time }}</p>
        <p>{{ cite.text }}</p>
        <span>笔记 {{ cite.id }} · 第 {{ cite.segment + 1 }} 段</span>
        <b v-if="cite.open">已复核原文片段</b>
        <a v-else-if="reviewable" href="#cl-guide-source" :aria-label="'复核第' + number + '家笔记 ' + cite.id + ' 原文'"
          @click.prevent="$emit('source', { number, key: cite.key })">核对原文</a>
      </blockquote>
    </article>`,
};

const GuideComparison = {
  components: { GuideEvidence },
  props: { comparison: { type: Object, required: true } },
  template: `
    <section class="cl-guide-comparison" aria-label="门店对比">
      <h3>门店对比 <span>本页 {{ comparison.rows.length }} 家</span></h3>
      <p v-if="comparison.summary">{{ comparison.summary }}</p>
      <p v-if="comparison.people">按 {{ comparison.people }} 人和门店人均估算，不含优惠。</p>
      <p v-if="comparison.bill" data-private>同一整单 {{ comparison.bill }}，按新购单张券估算，不叠加，未核实本人资格。</p>
      <p v-if="comparison.notes">依据 {{ comparison.notes.date }} {{ comparison.notes.daily ? "作者授权的站内笔记" : comparison.notes.delta ? "合成增量笔记" : "合成笔记" }}，已核对 {{ comparison.notes.progress }} 家。
        <template v-if="comparison.notes.degraded">检索已降级。</template>
      </p>
      <article v-for="row in comparison.rows" :key="row.shop.id" class="cl-guide-comparison-shop"
        :data-id="row.shop.id" :data-ordinal="row.ordinal">
        <h4><span class="cl-guide-number">{{ row.ordinal }}</span>{{ row.shop.name }}</h4>
        <dl>
          <div><dt>直线距离</dt><dd>{{ row.shop.distance || '未知' }}</dd></div>
          <div><dt>评分</dt><dd>{{ row.shop.score || '未知' }}</dd></div>
          <div><dt>人均</dt><dd>{{ row.shop.price == null ? '未知' : '¥' + row.shop.price }}</dd></div>
        </dl>
        <p v-if="comparison.people">{{ comparison.people }} 人估算 · {{ row.estimate || '暂无法估算' }}</p>
        <p v-if="row.shop.hours">{{ row.shop.hours }}</p>
        <p v-if="row.discount">{{ row.discount }}</p>
        <div v-if="row.offer" class="cl-guide-comparison-offer" data-private>
          <a :href="row.offer.url" :aria-label="'去原页查看' + row.shop.name + '的' + row.offer.title">
            {{ row.offer.title }} <i class="el-icon-arrow-right" aria-hidden="true"></i>
          </a>
          <p>购券 {{ row.offer.price }} · 补差 {{ row.offer.topUp }} · 合计 <b>{{ row.offer.spend }}</b></p>
          <p>核验于 {{ row.offer.time }}（北京时间）· 规则 {{ row.offer.version }}</p>
        </div>
        <guide-evidence v-for="item in row.evidence" :key="item.feature" :item="item"></guide-evidence>
      </article>
    </section>`,
};

export const GuideShops = {
  components: { GuideMap, GuideVouchers, GuideEvidence, GuideComparison },
  props: { result: { type: Object, required: true } },
  data() {
    return { map: false, selected: this.result.selected, picks: [] };
  },
  watch: {
    result(next) {
      this.picks = [];
      this.selected = next.selected;
    },
  },
  computed: {
    count() { return this.result.rows.filter(row => row.mapped).length; },
    focus() { return this.selected || this.result.rows.find(row => row.mapped)?.id; },
  },
  methods: {
    showMap(id) {
      this.selected = id;
      this.map = true;
      this.$nextTick(() => this.$refs.switches.scrollIntoView({ block: "nearest" }));
    },
  },
  template: `
    <section class="cl-guide-shops" aria-label="找店结果">
      <div v-if="result.tags.length" class="cl-guide-tags" aria-label="本轮筛选条件">
        <span v-for="(tag, i) in result.tags" :key="i">{{ tag }}</span>
      </div>
      <p class="cl-guide-muted" v-if="result.pending">{{ result.pending }}仍待核实</p>
      <p class="cl-guide-scope" v-if="result.scope">{{ result.scope }}</p>
      <p class="cl-guide-total" v-if="result.bill" data-private>预计整单 <b>{{ result.bill }}</b> · 单券比较，不叠加</p>
      <section class="cl-guide-notes" v-if="result.notes" aria-label="笔记核验范围">
        <b>{{ result.notes.label }} · 已核对 {{ result.notes.progress }} 家</b>
        <span>本页候选 {{ result.notes.eligible }} 家{{ result.hasMore ? '，不含下一页' : '' }}</span>
        <p>{{ result.notes.daily ? "依据作者授权的站内笔记" : result.notes.delta ? "依据合成增量笔记" : "依据合成笔记快照" }} · {{ result.notes.date }}</p>
        <p>{{ result.notes.degraded ? '已降级 · ' : '' }}{{ result.notes.method }}<template v-if="result.notes.unfinished">，部分核验未完成</template></p>
        <p>缺少依据不表示没有。设施和环境仅供参考，实时空位请向商家确认。</p>
      </section>
      <guide-comparison v-if="result.comparison" :comparison="result.comparison"></guide-comparison>
      <template v-if="result.rows.length">
        <div ref="switches" class="cl-guide-switches">
          <span>本页可标点 {{ count }} / {{ result.rows.length }} 家</span>
          <div role="group" aria-label="展示方式">
            <button :aria-pressed="String(!map)" @click="map = false">列表</button>
            <button :aria-pressed="String(map)" :disabled="!count" @click="map = true">地图</button>
          </div>
        </div>
        <guide-map v-if="map" :rows="result.rows" :selected="focus" @select="selected = $event"></guide-map>
        <ol class="cl-guide-places" aria-label="本页门店">
          <li v-for="(shop, i) in result.rows" :key="shop.id" :data-id="shop.id"
            :aria-current="String((map ? focus : selected) === shop.id)">
            <span class="cl-guide-number">{{ i + 1 }}</span>
            <div>
              <div class="cl-guide-place-head">
                <a :href="'/shop-detail.html?id=' + shop.id" :aria-label="'进入' + shop.name">
                  <strong>{{ shop.name }}</strong><i class="el-icon-arrow-right" aria-hidden="true"></i>
                </a>
                <label v-if="result.comparisonEnabled" class="cl-guide-compare-pick">
                  <input type="checkbox" v-model="picks" :value="i + 1" :aria-label="'选择第' + (i + 1) + '家对比'"
                    :disabled="picks.length >= 3 && !picks.includes(i + 1)">对比
                </label>
              </div>
              <div class="cl-guide-facts">
                <b v-if="shop.score"><i class="el-icon-star-on" aria-hidden="true"></i>{{ shop.score }}</b>
                <span v-if="shop.price != null">人均 ¥{{ shop.price }}</span>
                <span v-if="shop.distance">{{ shop.distance }}</span>
              </div>
              <p v-if="shop.hours" class="cl-guide-hours">{{ shop.hours }}</p>
              <button v-if="shop.mapped" class="cl-guide-address" :aria-label="'在地图查看' + shop.name"
                @click="showMap(shop.id)">
                <i class="el-icon-location-outline" aria-hidden="true"></i>{{ shop.address || "在地图上查看" }}
              </button>
              <p v-else><template v-if="shop.address">{{ shop.address }} · </template>暂无有效坐标</p>
              <p v-if="shop.reason" class="cl-guide-reason">{{ shop.reason }}</p>
              <button v-if="!result.notes && !shop.vouchers" class="cl-guide-check"
                :aria-label="'核对第' + (i + 1) + '家的安静程度'" @click="$emit('ask', '第' + (i + 1) + '家安静吗')">
                <i class="el-icon-reading" aria-hidden="true"></i>查安静程度
              </button>
            </div>
            <guide-evidence v-for="item in shop.evidence" :key="item.feature" :item="item" :number="i + 1"
              reviewable @source="$emit('source', $event)"></guide-evidence>
            <guide-vouchers :shop="shop" :number="i + 1" :bill="result.bill"
              :focused="shop.id === result.selected || result.rows.length === 1"
              @checkout="$emit('checkout', $event)"
              @ask="$emit('ask', $event)" @action="$emit('action', $event)"></guide-vouchers>
          </li>
        </ol>
        <div v-if="result.comparisonEnabled" class="cl-guide-compare-tools" :class="{ 'is-picking': picks.length }">
          <span aria-live="polite">{{ picks.length ? '已选 ' + picks.length + ' 家' : '勾选本页 2～3 家' }}</span>
          <button type="button" class="cl-guide-compare-submit" :disabled="picks.length < 2 || picks.length > 3"
            @click="$emit('compare', { source: result, picks })">对比已选门店</button>
        </div>
        <p v-if="result.comparisonEnabled" class="cl-guide-compare-hint">也可以问“第一家和第二家，晚餐哪家更安静？”</p>
      </template>
      <div class="cl-guide-pages" v-if="result.listVersion">
        <button v-if="result.page > 1" @click="$emit('ask', '上一页')">上一页</button>
        <button v-if="result.rows.length >= 2" @click="$emit('ask', '第二家在哪里')">第二家在哪里</button>
        <button v-if="result.hasMore" @click="$emit('ask', '下一页')">下一页</button>
      </div>
    </section>`,
};
