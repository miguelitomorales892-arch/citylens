import { OrderHistory, orderStatusName } from "./order-history.js";

// 消息只包含业务编号，标题与站内路径由前端按已知类型构造。
// 页面不使用消息中的任意字符串作为 URL，也不会复制已删除的正文。
const categories = [
  { kind: "", label: "全部" },
  { kind: "LIKE", label: "点赞", title: "赞了你的笔记", icon: "thumb" },
  { kind: "FOLLOW", label: "关注", title: "关注了你", icon: "user" },
  { kind: "COMMENT", label: "评论", title: "评论了你的笔记", icon: "chat-line-square" },
  { kind: "REPLY", label: "回复", title: "回复了你的评论", icon: "chat-dot-round" },
  { kind: "SECKILL", label: "秒杀成功", title: "抢购成功，订单已生成，请查看付款状态", icon: "tickets" },
  { kind: "FAILED", label: "秒杀失败", title: "抢购未成功，请查看申请结果", icon: "warning-outline" },
  { kind: "REFUND", label: "退款", title: "订单退款有新进展", icon: "tickets" },
];

function validId(id) {
  // 消息、笔记、评论和订单号都可能超过浏览器的安全整数范围。
  // 保留原十进制字符串，既不能截断编号，也不能插入额外的路径和查询参数。
  if (typeof id !== "string" && !Number.isSafeInteger(id)) return false;
  const value = String(id);
  return /^[1-9]\d{0,18}$/.test(value) && (value.length < 19 || value <= "9223372036854775807");
}

export function inboxLink(message) {
  const target = message.target_id;
  if (message.available !== 1 || !validId(target)) return "";
  switch (message.kind) {
    case "LIKE":
      return "/blog-detail.html?id=" + target;
    case "FOLLOW":
      return "/other-info.html?id=" + target;
    case "COMMENT":
    case "REPLY":
      return validId(message.source_id)
        ? "/blog-detail.html?id=" + target + "&comment=" + message.source_id + "#comment-heading"
        : "";
    case "FAILED":
      // 抢购失败可能根本没有生成订单，沿用原有的本人预约查询入口。
      return "/orders.html?request=" + target;
    case "SECKILL":
    case "REFUND":
      return "/orders.html?order=" + target;
    default:
      return "";
  }
}

export async function unreadCount(api, signal) {
  try {
    // 统计范围是当前账号下所有分类和所有页，当前屏幕上的未读行数不能代替总数。
    const { data } = await api("/inbox/unread", { signal, quiet: true });
    return Number.isSafeInteger(data) && data >= 0 ? data : null;
  } catch {
    // 计数失败时仍可浏览消息，保留“未知”和“没有未读”的区别。
    return null;
  }
}

function prepare(item) {
  const category = categories.find(({ kind }) => kind === item.kind);
  const actor = validId(item.actor_id) ? "用户 " + item.actor_id + " " : "";
  const social = ["LIKE", "FOLLOW", "COMMENT", "REPLY"].includes(item.kind);
  const when = new Date(item.created_at);
  return {
    ...item,
    title: (social ? actor : "") + (category?.title || "收到一条通知"),
    icon: category?.icon || "bell",
    reference: social ? "" : (item.kind === "FAILED" ? "申请编号 " : "订单编号 ") + item.target_id,
    time: item.created_at && !Number.isNaN(when.getTime()) ? when.toLocaleString("zh-CN") : "",
    link: inboxLink(item),
    busy: false,
    error: "",
  };
}

export const InboxPage = {
  props: {
    api: { type: Function, required: true },
    unread: Number,
  },
  data() {
    return { categories, kind: "", rows: [], before: 0, more: true, loading: false, error: "" };
  },
  created() {
    this.request = new AbortController();
  },
  mounted() {
    this.load();
  },
  beforeDestroy() {
    this.request.abort();
  },
  methods: {
    checkStart(id) {
      // 首次 ready 给出建连时的最大编号，之后只推送更大的消息。若首屏查询开始得更早，
      // 两者之间的新消息可能同时落在首屏和推送范围之外，此时从头再查一次当前分类。
      if (id !== "0" && (this.loading || !this.rows.length || BigInt(this.rows[0].id) < BigInt(id))) {
        return this.refresh();
      }
    },
    receive(item) {
      if (!validId(item?.id) || (this.kind && item.kind !== this.kind)) return;
      // 同一条消息可能先被列表查到，再由 SSE 补发。保留本人已经标记的已读状态，
      // 重复数据不能把它恢复成未读。推送只更新展示，不改变下一页应使用的 before。
      const current = this.rows.find((row) => String(row.id) === String(item.id));
      if (current) {
        if (item.unread === 0) current.unread = 0;
        if (item.available === 0) current.link = "";
        return;
      }
      // 补发数据按升序到达，页面按降序阅读。按原始编号插入也能处理列表晚于推送返回的情况。
      const index = this.rows.findIndex((row) => BigInt(row.id) < BigInt(item.id));
      this.rows.splice(index < 0 ? this.rows.length : index, 0, prepare(item));
    },
    filter(kind) {
      if (kind === this.kind || !categories.some((entry) => entry.kind === kind)) return;
      this.kind = kind;
      return this.refresh();
    },
    refresh() {
      // 分类切换和刷新都会从该分类最新一条开始，旧分类的请求即使晚到也不能覆盖新列表。
      this.request.abort();
      this.request = new AbortController();
      this.before = 0;
      this.rows = [];
      this.loading = false;
      this.more = true;
      this.$emit("refresh-count");
      return this.load();
    },
    async load() {
      if (this.loading || !this.more) return;
      this.loading = true;
      this.error = "";
      const { signal } = this.request;
      try {
        // 空分类使用接口默认值，首屏 before=0，此后用返回页最后一条消息的编号排他翻页。
        const { data } = await this.api("/inbox", { params: { kind: this.kind, before: this.before }, signal });
        if (signal.aborted) return;
        if (!Array.isArray(data) || data.some((item) => !validId(item?.id))) {
          throw new Error("消息数据不完整，请重试。");
        }
        for (const item of data) this.receive(item);
        const last = data[data.length - 1];
        this.more = data.length === 20 && String(last.id) !== String(this.before);
        if (last) this.before = last.id;
      } catch (error) {
        if (!signal.aborted) this.error = error.message;
      } finally {
        if (!signal.aborted) this.loading = false;
      }
    },
    async read(row, visit = false) {
      if (row.busy || (visit && !row.link)) return;
      const { signal } = this.request;
      row.busy = true;
      row.error = "";
      try {
        if (row.unread === 1) {
          // 详情跳转前先确认已读。多端可能同时处理同一封消息，所以重新查询全局未读数，
          // 不在浏览器按点击次数递减。已失效的通知仍可单独标记为已读。
          await this.api("/inbox/" + row.id + "/read", { method: "PUT", signal });
          if (signal.aborted) return;
          row.unread = 0;
          this.$emit("refresh-count");
        }
        if (visit && !signal.aborted) this.$emit("visit", row.link);
      } catch (error) {
        if (!signal.aborted) row.error = error.message;
      } finally {
        row.busy = false;
      }
    },
  },
  template: `
    <section class="inbox-page" aria-labelledby="inbox-heading">
      <div class="page-intro">
        <div>
          <span class="eyebrow">INBOX · 我的消息</span>
          <h1 id="inbox-heading">消息中心</h1>
          <p role="status">{{ unread == null ? '未读数暂不可用' : '全部分类共 ' + unread + ' 条未读' }}</p>
        </div>
        <button class="button outline" type="button" :disabled="loading" @click="refresh">
          刷新消息<i class="el-icon-refresh" aria-hidden="true"></i>
        </button>
      </div>
      <div class="panel">
        <div class="inbox-filter" role="group" aria-label="消息分类">
          <button v-for="category in categories" :key="category.kind" type="button"
            class="text-button" :aria-pressed="String(category.kind === kind)"
            @click="filter(category.kind)">{{ category.label }}</button>
        </div>
        <article v-for="row in rows" :key="row.id" class="inbox-row" :class="{ unread: row.unread === 1 }">
          <i :class="'el-icon-' + row.icon" aria-hidden="true"></i>
          <div>
            <h2><span v-if="row.unread === 1">未读</span>{{ row.title }}</h2>
            <p><time>{{ row.time }}</time> {{ row.reference }}</p>
            <p v-if="!row.link">原内容已删除或暂不可用。</p>
            <p v-if="row.error" class="form-error" role="alert">{{ row.error }}</p>
          </div>
          <button v-if="row.unread === 1" class="text-button" type="button"
            :disabled="row.busy" @click="read(row)">标记已读</button>
          <button v-if="row.link" class="button outline small" type="button"
            :disabled="row.busy" @click="read(row, true)">查看详情</button>
        </article>
        <div v-if="error" role="alert" class="error-state">
          {{ error }} <button type="button" class="text-button" @click="load">重试</button>
        </div>
        <p v-else-if="loading" class="inline-empty" role="status">正在加载消息…</p>
        <p v-else-if="!rows.length" class="inline-empty">{{ kind ? '这个分类还没有消息。' : '暂时没有消息。' }}</p>
        <div v-else-if="more" class="load-more">
          <button type="button" class="button soft" @click="load">查看更早的消息</button>
        </div>
      </div>
    </section>
  `,
};

// 旧订单可能已经不在列表首页。通过现有本人订单接口读取通知指定的订单，
// 由服务端核验归属，禁止从消息文案推断支付结果，也不逐页扫描所有订单。
export const InboxOrder = {
  components: { OrderHistory },
  props: {
    api: { type: Function, required: true },
    id: { type: String, required: true },
  },
  data() {
    return { detail: null, error: false };
  },
  mounted() {
    this.load();
  },
  beforeDestroy() {
    this.request?.abort();
  },
  methods: {
    orderStatusName,
    async load() {
      if (!validId(this.id)) {
        this.error = true;
        return;
      }
      this.request?.abort();
      const controller = new AbortController();
      this.request = controller;
      this.error = false;
      try {
        const { data } = await this.api("/voucher-order/" + this.id, { signal: controller.signal });
        if (controller.signal.aborted) return;
        if (String(data?.id) !== this.id) throw new Error("订单编号不一致");
        this.detail = { order_id: this.id, status: data.status, title: data.titleSnapshot ?? data.voucherTitle, pay_cents: data.payValueSnapshot ?? data.payValue };
      } catch {
        if (!controller.signal.aborted) this.error = true;
      }
    },
  },
  template: `
    <section class="order-card">
      <div class="order-top">消息关联订单 · {{ id }}</div>
      <div v-if="detail" class="order-main">
        <h3>{{ detail.title || '店铺优惠券' }}</h3>
        <span class="order-state">{{ orderStatusName(detail.status) }}</span>
      </div>
      <p v-else-if="error" class="error-state" role="alert">
        订单已不可用或暂时无法加载。<button type="button" class="text-button" @click="load">重试</button>
      </p>
      <p v-else role="status" class="inline-empty">正在核对订单…</p>
      <order-history v-if="detail" :api="api" :order="detail"></order-history>
    </section>
  `,
};
