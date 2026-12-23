import { coordinates, ShopMap } from "../shop-map.js";
import { GuideVouchers, validId, vouchersFor, voucherSummary } from "./vouchers.js";

const orders = { distance: "距离优先", score: "评分优先", price: "低价优先" };

function distance(meters) {
  if (!Number.isFinite(meters) || meters < 0) return "";
  return meters < 1000 ? Math.round(meters) + " 米" : (meters / 1000).toFixed(1) + " 公里";
}

// 仅显示 Java 本轮确认的条件。画像偏好属于请求，不能据此断言实际使用了画像。
function filters(value = {}) {
  const { category, keyword, area, minScore, maxPrice, radiusMeters, sort, recommend } = value;
  const tags = [category, keyword, area].filter(s => typeof s === "string" && s.trim());
  if (Number.isFinite(maxPrice)) tags.push("人均 ≤ " + maxPrice + " 元");
  if (Number.isFinite(minScore)) tags.push("评分 ≥ " + (minScore / 10).toFixed(1));
  if (Number.isFinite(radiusMeters)) tags.push(radiusMeters + " 米内");
  if (Object.hasOwn(orders, sort)) tags.push(orders[sort]);
  else if (recommend) tags.push("推荐排序");
  return tags;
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
    const requested = period(time);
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
  return { date, label, progress: checked + "/" + planned, eligible,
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
    vouchers: vouchersFor(card),
  };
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
  rows.forEach((row, i) => {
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
  return {
    rows, tags, notes, pending: pending(data.filters ?? {}, verified, notes), ...voucherSummary(data, rows),
    listVersion, page, hasMore: hasMore === true,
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

export const GuideShops = {
  components: { GuideMap, GuideVouchers },
  props: { result: { type: Object, required: true } },
  data() {
    return { map: false, selected: this.result.selected };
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
        <p>依据合成笔记快照 · {{ result.notes.date }}</p>
        <p>{{ result.notes.degraded ? '已降级 · ' : '' }}{{ result.notes.method }}<template v-if="result.notes.unfinished">，部分核验未完成</template></p>
        <p>缺少依据不表示没有。设施和环境仅供参考，实时空位请向商家确认。</p>
      </section>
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
              <a :href="'/shop-detail.html?id=' + shop.id" :aria-label="'进入' + shop.name">
                <strong>{{ shop.name }}</strong><i class="el-icon-arrow-right" aria-hidden="true"></i>
              </a>
              <div class="cl-guide-facts">
                <b v-if="shop.score"><i class="el-icon-star-on" aria-hidden="true"></i>{{ shop.score }}</b>
                <span v-if="shop.price != null">人均 ¥{{ shop.price }}</span>
                <span v-if="shop.distance">{{ shop.distance }}</span>
              </div>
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
            <article v-for="item in shop.evidence" :key="item.name" class="cl-guide-evidence" :data-verdict="item.verdict">
              <div><b>{{ item.name }} · {{ item.time }}</b><span>{{ item.label }}</span></div>
              <blockquote v-for="cite in item.quotes" :key="cite.key"
                :id="cite.open ? 'cl-guide-source' : null" :tabindex="cite.open ? -1 : null">
                <p>{{ cite.level }} · {{ cite.time }}</p>
                <p>{{ cite.text }}</p>
                <span>笔记 {{ cite.id }} · 第 {{ cite.segment + 1 }} 段</span>
                <b v-if="cite.open">已复核原文片段</b>
                <a v-else href="#cl-guide-source" :aria-label="'复核第' + (i + 1) + '家笔记 ' + cite.id + ' 原文'"
                  @click.prevent="$emit('source', { number: i + 1, key: cite.key })">核对原文</a>
              </blockquote>
            </article>
            <guide-vouchers :shop="shop" :number="i + 1" :bill="result.bill"
              :focused="shop.id === result.selected || result.rows.length === 1"
              @ask="$emit('ask', $event)" @action="$emit('action', $event)"></guide-vouchers>
          </li>
        </ol>
      </template>
      <div class="cl-guide-pages" v-if="result.listVersion">
        <button v-if="result.page > 1" @click="$emit('ask', '上一页')">上一页</button>
        <button v-if="result.rows.length >= 2" @click="$emit('ask', '第二家在哪里')">第二家在哪里</button>
        <button v-if="result.hasMore" @click="$emit('ask', '下一页')">下一页</button>
      </div>
    </section>`,
};
