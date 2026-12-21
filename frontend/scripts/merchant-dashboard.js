// 指标名称、显示顺序和趋势图共用同一份定义。点击任意指标即可按日查看它，
// 不在浏览器把每日 UV 相加，也不把每日百分比取平均充当整个区间的转化率。
const activity = [
  ["pv", "浏览次数"], ["logged_uv", "登录访客"], ["anonymous_uv", "匿名访客"],
  ["likes", "新增点赞"], ["comments", "新增评论"], ["claims", "秒杀预约"],
  ["orders", "建单次数"], ["payments", "付款次数"], ["uses", "核销次数"], ["refunds", "退款次数"],
];
const channels = [
  ["mock_payments", "模拟付款"], ["sandbox_payments", "沙箱付款"], ["free_claims", "免费券建单"],
];
const rates = [
  ["visit_order_rate", "访问下单率", "访问后同店下单人数 / 登录访客数"],
  ["claim_order_rate", "预约建单率", "预约后建成的订单数 / 秒杀预约次数"],
  ["payment_rate", "付款率", "本批已付款单数 / 可追踪的新订单数"],
  ["use_rate", "付款后核销率", "本批付款后核销单数 / 本批已付款单数"],
];
const groups = [activity, channels, rates];
const day = 86400000;
const timestamp = new Intl.DateTimeFormat("zh-CN", {
  timeZone: "Asia/Shanghai", dateStyle: "medium", timeStyle: "medium", hourCycle: "h23",
});

// 店铺统计按上海自然日切分。先得到上海的日期，再用 UTC 做纯日期运算，
// 避免操作系统时区或夏令时导致首尾多一天。默认范围含今天，共七天。
export function shanghaiToday(now = Date.now()) {
  return new Intl.DateTimeFormat("sv-SE", { timeZone: "Asia/Shanghai" }).format(now);
}

function validDate(value) {
  return /^\d{4}-\d{2}-\d{2}$/.test(value) && Number.isFinite(Date.parse(value))
    && new Date(value).toISOString().slice(0, 10) === value;
}

export function validRange(from, to, today) {
  return validDate(from) && validDate(to) && from >= "1970-01-01" && from <= to
    && to <= today && Date.parse(to) - Date.parse(from) <= 30 * day;
}

// 表单仅允许选择当前会话的授权门店。原样保留十进制长编号，排除代表全站的 0。
// 这层约束用于防止误选，实际访问权限仍由服务端对每次查询独立核验。
function allowedShop(shop) {
  const id = shop?.id;
  if (!Number.isSafeInteger(id) && typeof id !== "string") return false;
  const value = String(id);
  return /^[1-9]\d{0,18}$/.test(value) && (value.length < 19 || value <= "9223372036854775807");
}

export const MerchantDashboard = {
  props: { api: Function },
  data() {
    const to = shanghaiToday();
    return {
      shops: [], shopId: "", to, from: new Date(Date.parse(to) - 6 * day).toISOString().slice(0, 10),
      open: false, busy: false, shopError: false, error: "", report: null,
      groups, selected: activity[0],
    };
  },
  computed: {
    hasData() {
      // 尚无一条明细落库时只显示延迟提示，避免把全零的中间结果当作实际经营数字。
      return this.report?.summary && (this.report.status === "READY"
        || (this.report.status === "PENDING" && this.report.latest_event_ms != null));
    },
    daily() {
      if (!this.hasData) return [];
      const [key, , formula] = this.selected;
      const rows = this.report.trend;
      // 次数按区间内当日最大值展示，比例始终以 100% 为上限。缺失值不补零，
      // 零分母与真实的零转化在图旁保留不同文字，不能只靠柱子的长短区分。
      const max = formula ? 1 : Math.max(1, ...rows.map((row) => Number(row[key]) || 0));
      return rows.map((row) => ({
        date: row.date,
        value: this.format(row[key], formula),
        width: Math.max(0, Math.min(100, (Number(row[key]) || 0) / max * 100)) + "%",
      }));
    },
  },
  mounted() {
    // 只预取获授权店铺的名单。普通账号没有入口，也不会触发经营数据请求。
    this.loadShops();
  },
  beforeDestroy() {
    this.cancel();
  },
  methods: {
    today: shanghaiToday,
    time(value) {
      return Number.isSafeInteger(value) && value > 0 && value <= 8640000000000000
        ? timestamp.format(value) : "暂无记录";
    },
    format(value, formula) {
      if (!Number.isFinite(value)) return formula ? "暂无样本" : "—";
      return formula ? (value * 100).toFixed(1) + "%" : value.toLocaleString("zh-CN");
    },
    cancel() {
      // 切换店铺、改日期、收起或换号时先移除旧报表。即使传输层已经返回，
      // 请求自身的中止标记也能阻止迟到的结果覆盖当前选中的店铺或新时间范围。
      this.request?.abort();
      this.busy = false;
      this.report = null;
      this.error = "";
    },
    async loadShops() {
      if (this.busy) return;
      this.cancel();
      this.shops = [];
      this.open = false;
      this.shopError = false;
      const request = new AbortController();
      this.request = request;
      this.busy = true;
      try {
        const { data } = await this.api("/merchant/shops", { signal: request.signal });
        if (request.signal.aborted) return;
        if (!Array.isArray(data)) throw new Error();
        this.shops = data.filter(allowedShop);
        this.shopId = this.shops.length ? String(this.shops[0].id) : "";
      } catch {
        // 查询失败和普通用户无授权不同，保留只重试这一个接口的机会。
        if (!request.signal.aborted) this.shopError = true;
      } finally {
        if (!request.signal.aborted) this.busy = false;
      }
    },
    toggle() {
      this.open = !this.open;
      if (this.open) return this.refresh();
      this.cancel();
    },
    async refresh() {
      this.cancel();
      if (!this.open) return;
      if (!this.shops.some((shop) => String(shop.id) === this.shopId)) {
        this.error = "请选择本人获授权的店铺。";
        return;
      }
      if (!validRange(this.from, this.to, this.today())) {
        this.error = "请选择截至今天的连续 1 至 31 天，开始日期不能晚于结束日期。";
        return;
      }
      const request = new AbortController();
      this.request = request;
      this.busy = true;
      try {
        const { data } = await this.api("/merchant/dashboard", {
          params: { shopId: this.shopId, from: this.from, to: this.to },
          signal: request.signal,
        });
        if (request.signal.aborted) return;
        if (!["READY", "PENDING", "EMPTY", "DISABLED"].includes(data?.status)
            || (data.status === "READY" && !data.summary)) throw new Error();
        this.report = { ...data, trend: Array.isArray(data.trend) ? data.trend : [] };
      } catch {
        if (!request.signal.aborted) this.error = "看板读取失败，请刷新或重新查询授权店铺。";
      } finally {
        if (!request.signal.aborted) this.busy = false;
      }
    },
  },
  template: `
    <section v-if="shopError || shops.length" class="panel merchant-board" aria-label="商户看板">
      <div v-if="shopError" role="alert">
        无法读取授权店铺。<button type="button" class="text-button" @click="loadShops">重新查询</button>
      </div>
      <template v-else>
        <div class="panel-heading">
          <h2>商户看板</h2>
          <button type="button" class="text-button" :aria-expanded="String(open)"
            aria-controls="merchant-content" @click="toggle">
            {{ open ? "收起看板" : "查看经营数据" }}
            <i :class="open ? 'el-icon-arrow-up' : 'el-icon-arrow-down'" aria-hidden="true"></i>
          </button>
        </div>
        <div id="merchant-content" v-if="open">
          <form class="merchant-filters" @submit.prevent="refresh">
            <label>授权店铺
              <select v-model="shopId" @change="refresh">
                <option v-for="shop in shops" :key="shop.id" :value="String(shop.id)">
                  {{ shop.name }}（{{ shop.id }}）
                </option>
              </select>
            </label>
            <label>开始日期
              <input type="date" required v-model="from" min="1970-01-01" :max="today()" @input="cancel">
            </label>
            <label>结束日期
              <input type="date" required v-model="to" min="1970-01-01" :max="today()" @input="cancel">
            </label>
            <button type="submit" class="button primary small" :disabled="busy">
              <i class="el-icon-refresh" aria-hidden="true"></i>{{ busy ? "读取中…" : "刷新看板" }}
            </button>
          </form>
          <p class="merchant-hint">按上海时间统计，含首尾日期，最多 31 天。修改日期后请刷新看板。</p>
          <p v-if="error" role="alert" class="merchant-warning">
            {{ error }} <button type="button" class="text-button" @click="loadShops">重查授权店铺</button>
          </p>
          <template v-if="report">
            <p class="merchant-hint">
              本次查询 {{ time(report.as_of_ms) }}
              <span v-if="report.status !== 'DISABLED'"> · 区间最近事件 {{ time(report.latest_event_ms) }}</span>
            </p>
            <p v-if="report.status === 'DISABLED'" role="status" class="merchant-warning">尚未开启行为统计。</p>
            <p v-else-if="report.status === 'EMPTY'" role="status" class="merchant-hint">所选时间内暂无数据。</p>
            <p v-else-if="report.status === 'PENDING'" role="status" class="merchant-warning">
              统计有延迟，尚有 {{ format(report.pending) }} 条事件待同步。当前结果可能不完整，请稍后刷新。
            </p>
            <template v-if="hasData">
              <h3>区间汇总</h3>
              <p class="merchant-hint">点击指标查看每日趋势。访客按区间去重，登录访客和匿名访客分别统计。</p>
              <div v-for="(group, index) in groups" :key="index" class="merchant-metrics"
                :class="['activity', 'channels', 'rates'][index]">
                <button v-for="metric in group" :key="metric[0]" type="button"
                  :aria-pressed="String(selected[0] === metric[0])" @click="selected = metric">
                  {{ metric[1] }}
                  <strong>{{ format(report.summary[metric[0]], metric[2]) }}</strong>
                  <small v-if="metric[2]">{{ metric[2] }}</small>
                </button>
              </div>
              <p class="merchant-hint">
                付款和退款分别记录。模拟及沙箱付款均为测试，免费券建单不计付款。转化率分母为零时显示“暂无样本”。
              </p>
              <h3 id="merchant-trend" aria-live="polite">每日趋势 · {{ selected[1] }}</h3>
              <p class="merchant-hint">每天单独计算。前一天下单、当天付款会增加当天的付款次数。</p>
              <ol v-if="daily.length" class="merchant-trend" aria-labelledby="merchant-trend" tabindex="0">
                <li v-for="row in daily" :key="row.date">
                  <time :datetime="row.date">{{ row.date }}</time>
                  <span aria-hidden="true"><i :style="{ width: row.width }"></i></span>
                  <strong>{{ row.value }}</strong>
                </li>
              </ol>
              <p v-else class="merchant-hint">暂无每日明细。</p>
            </template>
          </template>
        </div>
      </template>
    </section>`,
};
