// 一处维护订单状态名称，订单卡片、体验页和流水不能对同一个状态给出不同解释。
// “可使用”表示已有券权益，免费券建单时也能直接进入此状态。
export function orderStatusName(status) {
  return {
    1: "待支付",
    2: "可使用",
    3: "已核销",
    4: "已关闭",
    5: "退款中",
    6: "已退款",
  }[Number(status)] || "状态待确认";
}

export function transitionTitle(row, cents) {
  // 创建流水的前置状态为 NULL。缺少价格快照也不能据此推断是零元券。
  const before = row.from_status == null ? "创建订单" : orderStatusName(row.from_status);
  const free = (cents === 0 || cents === "0") && Number(row.to_status) === 2;
  return before + " → " + orderStatusName(row.to_status) + (free ? "（免费券，未扣款）" : "");
}

export const OrderHistory = {
  props: {
    order: { type: Object, required: true },
    api: { type: Function, required: true },
  },
  data() {
    return { expanded: false, busy: false, error: "", rows: [] };
  },
  watch: {
    // 取消、退款或用户刷新会替换整笔订单，仅同步已经展开的流水。
    order() {
      if (this.expanded) this.loadHistory();
    },
  },
  beforeDestroy() {
    this.cancelHistory();
  },
  methods: {
    transitionTitle,
    cancelHistory() {
      this.activeRequest?.abort();
      this.activeRequest = null;
      this.busy = false;
    },
    toggleHistory() {
      this.expanded = !this.expanded;
      if (this.expanded) return this.loadHistory();
      this.cancelHistory();
    },
    async loadHistory() {
      // 订单列表一次可能有二十笔。用户展开哪张卡片才查询哪一笔，收起即取消。
      // 再次展开时重新读取服务端流水，避免展示已经失效的支付或核销信息。
      this.cancelHistory();
      this.rows = [];
      this.error = "";
      const id = this.order.order_id;
      if (!/^[1-9]\d{0,18}$/.test(String(id)) ||
          (typeof id === "number" && !Number.isSafeInteger(id))) {
        this.error = "订单编号异常，请刷新订单";
        return;
      }
      const controller = new AbortController();
      this.activeRequest = controller;
      this.busy = true;
      try {
        // 原样拼接经过检查的十进制订单号，保留 Java Long 的每一位。
        // 身份由服务器按登录令牌解析，请求中不传用户 ID。
        const result = await this.api("/voucher-order/" + id + "/history", {
          signal: controller.signal,
        });
        if (controller.signal.aborted) return;
        if (!Array.isArray(result.data)) throw new Error("流水数据不完整，请重试");
        // 沿用后端记录顺序，避免同一毫秒发生的两次转换被浏览器重新排错。
        this.rows = result.data;
      } catch (error) {
        if (!controller.signal.aborted) this.error = error.message;
      } finally {
        // 收起再展开时，前一次请求结束不能覆盖新请求的加载状态。
        if (this.activeRequest === controller) {
          this.activeRequest = null;
          this.busy = false;
        }
      }
    },
  },
  template: `
    <div class="order-history">
      <button type="button" class="text-button" @click="toggleHistory"
        :aria-expanded="String(expanded)" :aria-controls="'history-' + order.order_id">
        {{ expanded ? '收起状态流水' : '查看状态流水' }}
        <i :class="expanded ? 'el-icon-arrow-up' : 'el-icon-arrow-down'" aria-hidden="true"></i>
      </button>
      <div v-show="expanded" :id="'history-' + order.order_id" aria-live="polite">
        <p v-if="busy">正在查询状态流水…</p>
        <p v-else-if="error" class="form-error" role="alert">
          {{ error }} <button type="button" class="text-button" @click="loadHistory">重试</button>
        </p>
        <p v-else-if="!rows.length">这笔订单暂无状态流水，请以订单当前状态为准。</p>
        <ol v-else>
          <li v-for="row in rows" :key="row.business_ref + ':' + row.to_status">
            <strong>{{ transitionTitle(row, order.pay_cents) }}</strong>
            <time>{{ String(row.occurred_at || '时间未记录').replace('T', ' ') }}</time>
            <p>{{ row.reason || '未记录原因' }} · 业务单号 {{ row.business_ref || '—' }}</p>
          </li>
        </ol>
      </div>
    </div>
  `,
};
