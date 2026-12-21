import { id as adminId } from "./admin-access.js";
import { shanghaiToday, validRange } from "./merchant-dashboard.js";

const queues = {
  tasks: {
    title: "抢购申请",
    columns: { order_id: "订单号", voucher_id: "券编号", state: "状态", attempts: "尝试次数", updated_at: "更新时间" },
    hint: "仅列出最近更新的 100 条待核对或已失败申请。确认失败前请核实订单未落库。",
  },
  dead: {
    title: "抢购死信",
    columns: { message_id: "消息编号", order_id: "订单号", created_at: "记录时间" },
    hint: "最近 100 条无法处理的抢购消息。按订单号在抢购申请中核对处理状态。",
  },
  business: {
    title: "业务投递",
    columns: { id: "事件编号", kind: "业务类型", state: "状态", attempts: "投递次数", consume_attempts: "消费次数", created_at: "创建时间" },
    hint: "仅待核对事件允许重新投递，重试抢购履约事件也可能重启对应的抢购申请。",
  },
  failures: {
    title: "业务消费失败",
    columns: { consumer_group: "消费组", event_id: "事件编号", created_at: "记录时间" },
    hint: "最近 100 条失败记录。若事件仍待核对，可在业务投递中按编号核实。",
  },
  analytics: {
    title: "分析投递",
    columns: { event_id: "事件编号", shop_id: "门店", state: "状态", attempts: "尝试次数", created_at: "创建时间" },
    hint: "按创建时间列出前 100 条未发送的分析事件。门店编号 0 表示全站事件。",
  },
  analyticsFailures: {
    title: "分析消费失败",
    columns: { topic: "主题", partition_id: "分区", message_offset: "消息偏移量", created_at: "记录时间" },
    hint: "最近 100 条失败记录。可通过主题、分区和偏移量定位消息。",
  },
};
const states = { PENDING: "待投递", SENDING: "投递中", SENT: "已投递", REVIEW: "待核对", FAILED: "已失败" };
const kinds = { LIKE: "笔记点赞", FOLLOW: "关注关系", BLOG: "笔记赞数", INBOX: "消息未读数" };
const results = { DIFFERENCE: "有差异", REPAIRED: "已修复", REVIEW: "待复核", RETRY: "需重试" };
const issues = {
  PROCESSING: "处理中", REVIEW: "待核对", MISSING_ORDER: "缺少订单", VOUCHER_MISMATCH: "券不匹配",
  MISSING_RESERVATION: "缺少预约", RESERVATION_MISMATCH: "预约不匹配", ORDER_STATE_MISMATCH: "订单状态不符",
  UNRELEASED: "尚未返还", DONE: "已返还", PENDING: "待处理",
};
const metrics = {
  pv: "浏览次数", logged_uv: "登录访客", anonymous_uv: "匿名访客", active_users: "活跃用户",
  likes: "新增点赞", comments: "新增评论", claims: "抢购预约",
  orders: "创建订单", payments: "付款次数", uses: "核销次数", refunds: "退款次数",
};
const rates = {
  visit_order_rate: ["访问后下单率", "converted_users", "logged_uv"],
  claim_order_rate: ["预约后建单率", "claim_orders", "claims"],
  payment_rate: ["订单付款率", "paid_orders", "tracked_orders"],
  use_rate: ["付款后核销率", "used_orders", "paid_orders"],
};
const estimates = {
  pv: "浏览次数", logged_uv: "登录访客", anonymous_uv: "匿名访客",
  anonymous_estimate: "匿名访客估算", absolute_error: "绝对误差", relative_error: "相对误差",
};
const inventory = {
  initial_stock: "初始库存", database_remaining: "数据库余量", redis_remaining: "Redis 余量",
  persisted_orders: "已落库订单", released_orders: "已返还订单", unresolved_reservations: "未完成预约",
};
const operations = {
  publish: ["发布活动", "按数据库库存和活动时段初始化抢购入口。已有抢购记录的活动应先核对恢复。"],
  recover: ["恢复活动", "会先暂停抢购，按数据库库存重建 Redis 库存和购买资格。如有在途请求，活动会保持暂停。"],
  retry: ["重试申请", "将申请恢复为处理中，重新安排抢购履约。"],
  fail: ["判定失败并补偿", "将申请标为失败、通知用户并尝试释放预占库存与购买资格。已保存的失败状态不会因补偿失败而回滚。"],
  compensate: ["重试补偿", "仅尝试释放仍属于这笔失败申请的预占库存与购买资格。请先核对库存，已释放的资格不会再次回补。"],
  business: ["重新投递", "重置此业务事件的尝试次数并重新投递。抢购履约事件可能重新启动对应的待核对申请。"],
  analytics: ["重新投递", "使用原分析事件编号重新投递，并重置尝试次数。"],
  repair: ["修复本批", "服务端将按相同范围重新选取和核对记录。期间记录可能变化，将以最新数据库事实更新本批差异。"],
};
const pageSize = 20;
const eventPattern = /^[A-Za-z0-9][A-Za-z0-9:_-]{0,63}$/;

function validId(value) {
  if (typeof value !== "string" && !Number.isSafeInteger(value)) return false;
  return !!adminId(String(value));
}

function cell(value, key) {
  if (value == null || value === "") return "—";
  if (key === "state") return states[value] || "未知状态";
  if (key.endsWith("_at")) {
    const date = String(value).match(/^(\d{4}-\d\d-\d\d)[ T](\d\d:\d\d:\d\d)/);
    return date ? date[1] + " " + date[2] : "—";
  }
  if (typeof value === "number") return Number.isSafeInteger(value) ? String(value) : "—";
  return typeof value === "string" && /^[A-Za-z0-9_.:@+-]{1,100}$/.test(value) ? value : "—";
}

function percent(value) {
  return Number.isFinite(value) ? (value * 100).toFixed(1) + "%" : "无样本";
}

function failure(error, writing) {
  if (error.status === 403) return "当前账号没有管理权限。";
  if (error.status === 401) return "登录已过期，请重新登录。";
  if (error.status === 429) return "操作频繁，请稍后再试。";
  if (error.status === 200) return error.message;
  return writing ? "未能确认操作结果。请先重新查询、核对状态，再决定是否重试。" : "数据暂时无法读取，请重新查询。";
}

// 仅允许操作本次查询中可以处理的记录。权限、订单归属和状态仍由服务端逐笔核实。
function actions(queue, row) {
  if (queue === "tasks" && validId(row.order_id) && validId(row.voucher_id)) {
    if (row.state === "REVIEW") return ["retry", "fail"];
    if (row.state === "FAILED") return ["compensate"];
  }
  if (row.state !== "REVIEW") return [];
  if (queue === "business" && validId(row.id)) return ["business"];
  if (queue === "analytics" && typeof row.event_id === "string" && eventPattern.test(row.event_id)) return ["analytics"];
  return [];
}

export const AdminOps = {
  props: {
    api: { type: Function, required: true },
    section: { type: String, required: true },
    shopId: { type: String, default: "" },
    voucherId: { type: String, default: "" },
  },
  data() {
    const today = shanghaiToday();
    return {
      queues, states, kinds, results, issues, metrics, rates, estimates, inventory, operations,
      busy: false, error: "", notice: "", pending: null,
      shop: this.shopId || "0", from: new Date(Date.parse(today) - 6 * 86400000).toISOString().slice(0, 10),
      to: today, days: 7, activity: null, visitors: null, visitorError: "",
      voucher: this.voucherId || "", report: null,
      queue: this.section === "inventory" ? "tasks" : "business", filter: "",
      rows: [], loaded: false, page: 1, total: 0, pageSize,
      kind: "LIKE", after: "0", limit: "50", scan: null,
    };
  },
  computed: {
    tabs() {
      return this.section === "inventory" ? ["tasks", "dead"] : ["business", "failures", "analytics", "analyticsFailures"];
    },
    canRecover() {
      return this.report && this.report.database_consistent === true && this.report.unresolved_reservations === 0;
    },
  },
  async mounted() {
    if (this.section === "analytics") await this.loadStats();
    if (this.section === "inventory" || this.section === "events") {
      await this.loadQueue();
      if (this.section === "inventory" && this.voucher && !this.disposed) {
        const queueError = this.error;
        await this.reconcile();
        if (queueError) this.error = "抢购申请加载失败，请刷新列表。" + this.error;
      }
    }
  },
  beforeDestroy() {
    this.disposed = true;
    this.active?.abort();
    this.$refs.confirm?.close();
  },
  methods: {
    today: shanghaiToday,
    cell,
    percent,
    actions,
    clear() {
      this.error = "";
      this.notice = "";
      this.pending = null;
    },
    async run(job, writing = false) {
      if (this.busy || this.pending || this.disposed) return;
      this.clear();
      this.busy = true;
      const controller = new AbortController();
      this.active = controller;
      try {
        await job(controller.signal);
      } catch (error) {
        if (!controller.signal.aborted) this.error = failure(error, writing);
      } finally {
        if (!controller.signal.aborted) {
          this.busy = false;
          if (writing || this.error) this.$nextTick(() => this.$refs.feedback?.scrollIntoView({ block: "nearest" }));
        }
      }
    },
    clearStats() {
      this.clear();
      this.activity = null;
      this.visitors = null;
      this.visitorError = "";
    },
    loadStats() {
      return this.run(async (signal) => {
        this.clearStats();
        const { from, to, days } = this;
        const shopId = this.shop.trim();
        if (shopId !== "0" && !validId(shopId)) {
          this.error = "请输入有效门店编号。查询全站请填 0。";
          return;
        }
        if (!validRange(from, to, shanghaiToday()) || ![1, 7].includes(days)) {
          this.error = "请选择截至今天的连续 1 至 31 天。";
          return;
        }
        const [report, uv] = await Promise.allSettled([
          this.api("/ops/activity", { params: { shopId, from, to }, signal }),
          shopId === "0" ? null : this.api("/ops/visitors", { params: { shopId, end: to, days }, signal }),
        ]);
        if (signal.aborted) return;
        if (report.status === "rejected") this.error = failure(report.reason, false);
        else if (report.value.data?.pv != null) this.activity = report.value.data;
        else this.error = "活动统计暂时不可用。";
        if (shopId !== "0") {
          if (uv.status === "rejected") this.visitorError = failure(uv.reason, false);
          else if (uv.value.data?.pv != null) this.visitors = uv.value.data;
          else this.visitorError = "访客统计暂时不可用。";
        }
      });
    },
    async fetchQueue(signal, queue, page) {
      this.rows = [];
      this.loaded = false;
      this.queue = queue;
      this.page = page;
      this.total = 0;
      const params = { page, size: pageSize, state: this.filter || undefined };
      let result;
      switch (queue) {
        case "tasks": result = await this.api("/ops/seckill/tasks", { signal }); break;
        case "dead": result = await this.api("/ops/seckill/dead-letters", { signal }); break;
        case "business": result = await this.api("/ops/outbox", { params, signal }); break;
        case "failures": result = await this.api("/ops/messages/failures", { signal }); break;
        case "analytics": result = await this.api("/ops/analytics/outbox", { signal }); break;
        case "analyticsFailures": result = await this.api("/ops/analytics/failures", { signal }); break;
        default: return;
      }
      if (signal.aborted) return;
      if (!Array.isArray(result.data)) throw new Error();
      const fields = Object.keys(queues[queue].columns);
      // 忽略任意额外字段，包括消息正文、异常详情、令牌和用户资料。
      this.rows = result.data.map(row => {
        const item = Object.fromEntries(fields.map(key => [key, row[key]]));
        if (queue === "business" && row.kind === "SECKILL_FULFILL" && validId(row.aggregate_id)) {
          item.order_id = row.aggregate_id;
        }
        return item;
      });
      this.total = queue === "business" ? Number(result.total || 0) : this.rows.length;
      this.loaded = true;
    },
    loadQueue(queue = this.queue, page = 1) {
      if (!this.tabs.includes(queue) || !Number.isSafeInteger(page) || page < 1) return;
      return this.run(signal => this.fetchQueue(signal, queue, page));
    },
    async fetchInventory(signal) {
      this.report = null;
      const id = this.voucher.trim();
      if (!validId(id)) {
        this.error = "请填写有效的限时券编号。";
        return;
      }
      const { data } = await this.api("/ops/seckill/" + id + "/reconcile", { signal });
      if (signal.aborted) return;
      if (String(data?.voucher_id) !== id || typeof data.database_consistent !== "boolean") throw new Error();
      this.report = data;
    },
    reconcile() {
      return this.run(signal => this.fetchInventory(signal));
    },
    resetScan() {
      this.scan = null;
      this.clear();
    },
    inspect() {
      return this.run(async (signal) => {
        this.scan = null;
        const after = this.after.trim();
        const limit = Number(this.limit);
        if ((after !== "0" && !validId(after)) || !/^[1-9]\d{0,2}$/.test(this.limit) || limit > 200) {
          this.error = "起始编号应为非负整数，每批可检查 1 至 200 条。";
          return;
        }
        const params = { kind: this.kind, after, limit };
        const { data } = await this.api("/ops/consistency", { params, signal });
        if (!signal.aborted) this.showBatch(data, params, false);
      });
    },
    showBatch(data, params, repaired) {
      if (!Array.isArray(data?.details) || data.differences !== data.details.length ||
          !Number.isInteger(data.checked) || data.checked < data.differences || data.checked > params.limit) throw new Error();
      this.scan = { ...data, params: Object.freeze(params), repairedBatch: repaired };
    },
    nextBatch() {
      if (!this.scan || !validId(this.scan.next) || this.busy || this.pending) return;
      this.after = String(this.scan.next);
      return this.inspect();
    },
    ask(action, row) {
      if (this.busy || this.pending || this.disposed) return;
      let id, target, params;
      if (action === "repair") {
        if (this.section !== "consistency" || !this.scan?.differences || this.scan.repairedBatch) return;
        params = this.scan.params;
        if (params.kind === "INBOX") return;
        target = kinds[params.kind] + " · 起始编号 " + params.after + " 之后，最多 " + params.limit +
          " 条。本次检查发现 " + this.scan.differences + " 处差异。";
      } else if (action === "publish" || action === "recover") {
        if (this.section !== "inventory" || !this.report || !this.canRecover) return;
        id = String(this.report.voucher_id);
        if (id !== this.voucher.trim() || !validId(id)) return;
        target = "限时券 " + id + " · 当前数据库余量 " + this.report.database_remaining + " 张";
      } else {
        if (!this.rows.includes(row) || !actions(this.queue, row).includes(action)) return;
        if (this.queue === "tasks") {
          id = String(row.order_id);
          target = "申请 " + id + " · 限时券 " + row.voucher_id;
        } else {
          id = String(this.queue === "business" ? row.id : row.event_id);
          target = (this.queue === "business" ? "业务事件 " : "分析事件 ") + id;
          if (row.order_id) target += " · 抢购申请 " + row.order_id;
        }
      }
      this.clear();
      this.pending = Object.freeze({ action, id, target, params });
      this.$nextTick(() => {
        if (this.pending && !this.disposed) this.$refs.confirm?.showModal();
      });
    },
    cancel() {
      this.$refs.confirm?.close();
      this.pending = null;
    },
    confirmAction() {
      if (!this.pending || this.busy || this.disposed) return;
      const { action, id, params } = this.pending;
      this.cancel();
      return this.run(async (signal) => {
        // 立即移除旧操作入口。网络断开时先重新查询，不自动重放写请求。
        const publication = action === "publish" || action === "recover";
        if (action === "repair") this.scan = null;
        else {
          this.report = null;
          if (!publication) {
            this.loaded = false;
            this.rows = [];
          }
        }
        switch (action) {
          case "publish": await this.api("/ops/seckill/" + id + "/publish", { method: "POST", signal }); break;
          case "recover": await this.api("/ops/seckill/" + id + "/recover", { method: "POST", signal }); break;
          case "retry": await this.api("/ops/seckill/requests/" + id + "/retry", { method: "POST", signal }); break;
          case "fail":
          case "compensate": await this.api("/ops/seckill/requests/" + id + "/fail", { method: "POST", signal }); break;
          case "business": await this.api("/ops/outbox/" + id + "/retry", { method: "POST", signal }); break;
          case "analytics": await this.api("/ops/analytics/outbox/" + id + "/retry", { method: "POST", signal }); break;
          case "repair": {
            const { data } = await this.api("/ops/consistency", { method: "POST", params, signal });
            if (signal.aborted) return;
            this.showBatch(data, params, true);
            this.notice = "本批核对完成，已修复 " + data.repaired + " 处。请查看处理结果。";
            return;
          }
          default: return;
        }
        if (signal.aborted) return;
        this.notice = operations[action][0] + "请求已处理（" + id + "）。";
        if (action === "fail" || action === "compensate") {
          this.notice += "请重新核对库存，已释放的资格不会重复返还。";
        }
        try {
          if (publication) await this.fetchInventory(signal);
          else await this.fetchQueue(signal, this.queue, this.page);
        } catch {
          if (!signal.aborted) this.error = "操作已提交，刷新结果失败。请重新查询最新状态。";
        }
      }, true);
    },
  },
  template: `
    <div class="admin-ops" :aria-busy="String(busy)">
      <div v-if="notice || error" class="ops-feedback" ref="feedback" role="status">
        <p v-if="notice">{{ notice }}</p>
        <p v-if="error" class="admin-error">{{ error }}</p>
      </div>

      <template v-if="section === 'analytics'">
        <form class="admin-panel" @submit.prevent="loadStats">
          <div class="admin-head">
            <h2>统计范围</h2>
            <span class="admin-hint">按上海时间统计，最多 31 天</span>
          </div>
          <div class="ops-filter">
            <label class="admin-field">门店编号（0 为全站）
              <input v-model="shop" :disabled="busy" inputmode="numeric" maxlength="19" required @input="clearStats">
            </label>
            <label class="admin-field">开始日期
              <input type="date" v-model="from" min="1970-01-01" :max="today()" required :disabled="busy" @input="clearStats">
            </label>
            <label class="admin-field">结束日期
              <input type="date" v-model="to" min="1970-01-01" :max="today()" required :disabled="busy" @input="clearStats">
            </label>
            <label v-if="shop.trim() !== '0'" class="admin-field">门店访客窗口
              <select v-model.number="days" :disabled="busy" @change="clearStats">
                <option value="1">结束日当天</option>
                <option value="7">截至结束日的 7 天</option>
              </select>
            </label>
            <button class="admin-btn primary" :disabled="busy">{{ busy ? '查询中…' : '查询统计' }}</button>
          </div>
        </form>
        <p v-if="activity && activity.analytics_enabled === false" class="ops-warning" role="status">
          当前未开启行为采集，以下仅展示已入库事件。
        </p>
        <section class="admin-panel" v-if="activity">
          <div class="admin-head">
            <h2>{{ shop.trim() === '0' ? '全站活动' : '门店 ' + shop.trim() + ' 的活动' }}</h2>
            <span class="admin-hint">{{ from }} 至 {{ to }}</span>
          </div>
          <dl class="ops-stats">
            <div v-for="(label, key) in metrics" :key="key">
              <dt>{{ label }}</dt><dd>{{ cell(activity[key], key) }}</dd>
            </div>
            <div v-if="shop.trim() === '0'"><dt>新增关注</dt><dd>{{ cell(activity.follows, 'follows') }}</dd></div>
          </dl>
          <p class="admin-hint">匿名访客与登录访客分别去重，可能重叠。行为采集存在延迟，零次表示当前没有对应记录。</p>
          <h3>订单转化</h3>
          <dl class="ops-stats ops-rates">
            <div v-for="(metric, key) in rates" :key="key">
              <dt>{{ metric[0] }}</dt><dd>{{ percent(activity[key]) }}</dd>
              <small>{{ activity[metric[1]] }} / {{ activity[metric[2]] }}</small>
              <meter v-if="activity[key] != null" min="0" max="1" :value="activity[key]" :aria-label="metric[0]"></meter>
            </div>
          </dl>
          <p class="admin-hint">访问后下单按同店访客去重。付款和核销转化仅统计区间内可追踪的新订单。</p>
        </section>
        <section class="admin-panel" v-if="visitorError || visitors">
          <div class="admin-head"><h2>门店访客</h2><span class="admin-hint">截至 {{ to }} 的 {{ days }} 天</span></div>
          <p v-if="visitorError" class="admin-error" role="alert">{{ visitorError }}</p>
          <template v-if="visitors">
            <dl class="ops-stats">
              <div v-for="(label,key) in estimates" :key="key">
                <dt>{{ label }}</dt>
                <dd>{{ key === 'relative_error' && visitors.estimate_available ? percent(visitors[key]) : cell(visitors[key], key) }}</dd>
              </div>
            </dl>
            <p v-if="!visitors.estimate_available" class="admin-hint">当前窗口暂无估算值，访客数来自去重统计。</p>
          </template>
        </section>
      </template>

      <section v-if="section === 'inventory'" class="admin-panel">
        <div class="admin-head"><h2>限时券库存</h2><span class="admin-hint">核对后可发布或恢复活动</span></div>
        <form class="ops-filter" @submit.prevent="reconcile">
          <label class="admin-field">限时券编号
            <input v-model="voucher" inputmode="numeric" maxlength="19" required :disabled="busy"
              placeholder="输入已创建的限时券编号" @input="report = null; clear()">
          </label>
          <button class="admin-btn primary" :disabled="busy">核对库存</button>
        </form>
        <template v-if="report">
          <h3>券 {{ report.voucher_id }} · 对账结果</h3>
          <div class="ops-checks">
            <span :class="{ warn: !report.database_consistent }">
              {{ report.database_consistent ? '数据库库存平衡' : '数据库库存不平衡' }}
            </span>
            <span :class="{ warn: report.redis_difference !== 0 }">
              {{ report.redis_difference == null ? 'Redis 库存缺失' : 'Redis 差额 ' + report.redis_difference }}
            </span>
          </div>
          <dl class="ops-stats">
            <div v-for="(label,key) in inventory" :key="key">
              <dt>{{ label }}</dt><dd>{{ cell(report[key], key) }}</dd>
            </div>
          </dl>
          <p class="admin-hint">差额为数据库余量减去 Redis 余量和未完成预约，在途消息可能造成暂时差异。</p>
          <details v-if="report.release_details && report.release_details.length" class="ops-ledger">
            <summary>返还与异常明细（{{ report.release_details.length }}）</summary>
            <div class="admin-scroll">
              <table class="admin-table">
                <thead><tr><th>订单号</th><th>状态</th><th>数据库变动</th><th>Redis 变动</th></tr></thead>
                <tbody>
                  <tr v-for="entry in report.release_details" :key="entry.order_id">
                    <td>{{ entry.order_id }}</td><td>{{ issues[entry.issue] || cell(entry.issue, 'issue') }}</td>
                    <td>{{ cell(entry.before_stock, '') }} → {{ cell(entry.after_stock, '') }}</td>
                    <td>{{ cell(entry.redis_before, '') }} → {{ cell(entry.redis_after, '') }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </details>
          <p v-if="!canRecover" class="ops-warning">请先处理未完成预约并核实库存平衡，再重新核对。</p>
          <div class="ops-actions">
            <button class="admin-btn" :disabled="busy || !canRecover" @click="ask('publish')">发布活动</button>
            <button class="admin-btn danger" :disabled="busy || !canRecover" @click="ask('recover')">恢复活动</button>
          </div>
        </template>
      </section>

      <section v-if="section === 'inventory' || section === 'events'" class="admin-panel">
        <div class="admin-head">
          <div class="ops-tabs" role="group" aria-label="选择队列">
            <button v-for="key in tabs" :key="key" :aria-pressed="String(queue === key)" :disabled="busy"
              @click="loadQueue(key)">{{ queues[key].title }}</button>
          </div>
          <div class="ops-tools">
            <select v-if="queue === 'business'" v-model="filter" aria-label="投递状态" :disabled="busy" @change="loadQueue()">
              <option value="">全部未完成</option>
              <option v-for="value in ['PENDING','SENDING','SENT','REVIEW']" :key="value" :value="value">{{ states[value] }}</option>
            </select>
            <button class="admin-btn" :disabled="busy" @click="loadQueue(queue,page)">
              <i class="el-icon-refresh" aria-hidden="true"></i> 刷新列表
            </button>
          </div>
        </div>
        <p class="admin-hint">{{ queues[queue].hint }}</p>
        <div class="admin-scroll" v-if="rows.length">
          <table class="admin-table">
            <thead><tr>
              <th v-for="(label,key) in queues[queue].columns" :key="key" scope="col">{{ label }}</th>
              <th v-if="['tasks','business','analytics'].includes(queue)">操作</th>
            </tr></thead>
            <tbody>
              <tr v-for="(row, index) in rows" :key="index">
                <td v-for="(label, key) in queues[queue].columns" :key="key">
                  <span :class="key === 'state' ? 'ops-state ops-' + row.state : ''">{{ cell(row[key],key) }}</span>
                  <small v-if="key === 'kind' && row.order_id" class="ops-reference">申请 {{ row.order_id }}</small>
                </td>
                <td v-if="['tasks','business','analytics'].includes(queue)">
                  <div class="ops-tools">
                    <button v-for="action in actions(queue,row)" :key="action" class="admin-btn" :disabled="busy"
                      :class="{ danger: action === 'fail' || action === 'compensate' }"
                      @click="ask(action,row)">{{ operations[action][0] }}</button>
                    <span v-if="!actions(queue,row).length">—</span>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-else-if="busy || loaded" class="ops-empty" role="status">
          <i :class="busy ? 'el-icon-loading' : 'el-icon-folder-opened'" aria-hidden="true"></i>
          {{ busy ? '读取中…' : '本页暂无' + queues[queue].title + '记录' }}
        </p>
        <div v-if="queue === 'business' && loaded" class="ops-paging">
          <span>共 {{ total }} 条 · 第 {{ page }} 页</span>
          <button class="admin-btn" :disabled="busy || page === 1" @click="loadQueue(queue,page-1)">上一页</button>
          <button class="admin-btn" :disabled="busy || page * pageSize >= total" @click="loadQueue(queue,page+1)">下一页</button>
        </div>
      </section>

      <section v-if="section === 'consistency'" class="admin-panel">
        <div class="admin-head"><h2>核对数据</h2><span class="admin-hint">每批最多检查 200 条</span></div>
        <form class="ops-filter" @submit.prevent="inspect">
          <label class="admin-field">核对类型
            <select v-model="kind" :disabled="busy" @change="after='0'; resetScan()">
              <option v-for="(name,key) in kinds" :key="key" :value="key">{{ name }}</option>
            </select>
          </label>
          <label class="admin-field">起始编号（不含）
            <input v-model="after" required inputmode="numeric" maxlength="19" :disabled="busy" @input="resetScan">
          </label>
          <label class="admin-field">每批条数
            <input v-model="limit" required inputmode="numeric" maxlength="3" :disabled="busy" @input="resetScan">
          </label>
          <button class="admin-btn primary" :disabled="busy">只读检查</button>
        </form>
        <p class="admin-hint">从 0 开始可检查第一批。{{ kind === 'INBOX' ? '未读数仅供核对，不能代替用户将消息标记为已读。' : '检查不会修改数据，发现差异后可单独确认修复。' }}</p>
        <template v-if="scan">
          <h3>{{ kinds[scan.params.kind] }} · {{ scan.repairedBatch ? '处理结果' : '检查结果' }}</h3>
          <dl class="ops-stats">
            <div><dt>已检查</dt><dd>{{ scan.checked }}</dd></div>
            <div><dt>发现差异</dt><dd>{{ scan.differences }}</dd></div>
            <div><dt>已修复</dt><dd>{{ scan.repaired }}</dd></div>
          </dl>
          <div class="admin-scroll" v-if="scan.differences">
            <table class="admin-table">
              <thead><tr><th>对象</th><th>原值</th><th>期望值</th><th v-if="scan.repairedBatch">处理后</th><th>状态</th></tr></thead>
              <tbody>
                <tr v-for="(row,i) in scan.details" :key="i">
                  <td>{{ ['BLOG','LIKE'].includes(scan.params.kind) ? '笔记 ' + row.target_id : '第 ' + (i+1) + ' 项' }}</td>
                  <td>{{ row.before }}</td><td>{{ row.expected }}</td>
                  <td v-if="scan.repairedBatch">{{ row.after }}</td><td>{{ results[row.state] || '待复核' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="admin-hint">{{ scan.checked ? '本批未发现差异。' : '当前范围没有可核对的记录。' }}</p>
          <div class="ops-actions">
            <button v-if="scan.differences && !scan.repairedBatch && kind !== 'INBOX'" class="admin-btn danger"
              :disabled="busy" @click="ask('repair')">修复本批</button>
            <button v-if="scan.next" class="admin-btn" :disabled="busy" @click="nextBatch">检查下一批</button>
            <span v-else class="admin-hint">已到最后一批</span>
          </div>
        </template>
      </section>

      <dialog ref="confirm" class="ops-confirm" aria-labelledby="ops-title" @cancel.prevent="cancel">
        <template v-if="pending">
          <h2 id="ops-title">确认{{ operations[pending.action][0] }}？</h2>
          <strong>{{ pending.target }}</strong>
          <p>{{ operations[pending.action][1] }}</p>
          <div class="ops-actions">
            <button class="admin-btn" autofocus @click="cancel">取消</button>
            <button class="admin-btn danger" :disabled="busy" @click="confirmAction">确认{{ operations[pending.action][0] }}</button>
          </div>
        </template>
      </dialog>
    </div>`,
};
