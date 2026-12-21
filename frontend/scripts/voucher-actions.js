import { money } from "./api.js";

// 与后端一致，32 字节随机数按 Base64URL 编码后为 43 个字符。这里仅用于识别
// 误粘贴、截断或格式错误的内容，凭证是否有效仍由服务端在核销事务中判定。
const CREDENTIAL = /^[A-Za-z0-9_-]{43}$/;

// 订单号和门店号在后端都是正的 Java Long。已丢失精度的 Number 无法还原，
// 遇到这种输入就停止请求。字符串直接按十进制位数和上界校验，避免转成浮点数。
function validId(value) {
  if (typeof value !== "string" && !Number.isSafeInteger(value)) return false;
  const id = String(value);
  return /^[1-9]\d{0,18}$/.test(id) && (id.length < 19 || id <= "9223372036854775807");
}

export const VoucherActions = {
  props: {
    order: { type: Object, required: true },
    api: { type: Function, required: true },
  },
  data() {
    return { busy: false, credential: "", confirming: false, error: "" };
  },
  computed: {
    canIssue() {
      // 免费券直接进入可使用状态，领取凭证无需检查支付金额。
      return this.order.status === 2 && validId(this.order.order_id);
    },
    canRefund() {
      // 早期订单可能有价格但没有支付流水。由服务端核对渠道记录，
      // 状态 5 表示继续原退款，不能再次核销或发起另一笔退款。
      return this.order.refundable === true && [2, 5].includes(this.order.status) &&
        Number(this.order.pay_cents) > 0 && validId(this.order.order_id);
    },
  },
  watch: {
    order() {
      this.reset();
    },
  },
  beforeDestroy() {
    this.reset();
  },
  methods: {
    money,
    clearCredential() {
      clearTimeout(this.expiryTimer);
      this.credential = "";
    },
    reset() {
      // 刷新、翻页或退出登录后，即使前一笔请求已经发出，也不能把旧码画回新卡片。
      this.activeRequest?.abort();
      this.activeRequest = null;
      this.clearCredential();
      this.busy = false;
      this.confirming = false;
      this.error = "";
    },
    async issue() {
      if (this.busy || this.confirming || !this.canIssue || this.credential) return;
      this.error = "";
      const controller = new AbortController();
      this.activeRequest = controller;
      this.busy = true;
      // 从发出请求开始计算展示时间，扣掉网络等待。实际失效时间由服务器判断，
      // 短期凭证只在这张卡片中保存，绝不写入 URL、浏览器存储、日志或通用消息框。
      const deadline = Date.now() + 120000;
      try {
        const result = await this.api("/voucher-order/" + this.order.order_id + "/credential", {
          method: "POST",
          signal: controller.signal,
        });
        if (controller.signal.aborted || !this.canIssue) return;
        const remaining = deadline - Date.now();
        if (typeof result.data !== "string" || !CREDENTIAL.test(result.data) || remaining <= 0) {
          this.error = "凭证无效，请重新获取。";
          return;
        }
        this.credential = result.data;
        this.expiryTimer = setTimeout(this.clearCredential, remaining);
      } catch {
        if (!controller.signal.aborted) this.error = "暂时无法获取凭证，请刷新订单后重试。";
      } finally {
        if (this.activeRequest === controller) {
          this.activeRequest = null;
          this.busy = false;
        }
      }
    },
    askRefund() {
      if (this.busy || !this.canRefund) return;
      this.clearCredential();
      this.error = "";
      this.confirming = true;
    },
    async refund() {
      if (!this.confirming || !this.canRefund || this.busy) return;
      this.busy = true;
      const controller = new AbortController();
      this.activeRequest = controller;
      let number = null;
      try {
        // 初次申请和处理中重试共用同一订单路径。金额、原支付流水和退款编号
        // 均由服务器确定，浏览器不会在重试时生成新的业务编号。
        const result = await this.api("/voucher-order/" + this.order.order_id + "/refund", {
          method: "POST",
          signal: controller.signal,
        });
        if (typeof result.data === "string" && result.data.trim()) number = result.data;
      } catch {
        // 请求超时可能发生在渠道已经处理之后。刷新列表核对结果，不自动重复申请退款。
        number = null;
      } finally {
        if (!controller.signal.aborted) {
          this.activeRequest = null;
          this.confirming = false;
          this.busy = false;
          this.$emit("refund", number);
        }
      }
    },
  },
  template: `
    <div v-if="canIssue || canRefund" class="voucher-actions">
      <div v-if="confirming" class="voucher-controls">
        <span>{{ order.status === 5 ? '继续处理原退款' : '确认退款' }} ¥{{ money(order.pay_cents) }}？退款期间无法核销。</span>
        <button type="button" class="button outline small" :disabled="busy"
          @click="confirming = false">返回</button>
        <button type="button" class="button primary small" :disabled="busy"
          @click="refund">{{ busy ? '正在提交…' : order.status === 5 ? '确认重试' : '确认退款' }}</button>
      </div>
      <div v-else class="voucher-controls">
        <button v-if="credential" type="button" class="button soft small" @click="clearCredential">收起凭证</button>
        <button v-else-if="canIssue" type="button" class="button primary small" :disabled="busy"
          @click="issue">{{ busy ? '正在获取…' : '出示核销凭证' }}</button>
        <button v-if="canRefund" type="button" class="button outline small" :disabled="busy"
          @click="askRefund">{{ order.status === 5 ? '重试原退款' : '申请退款' }}</button>
      </div>
      <div v-if="credential" class="voucher-credential">
        <code>{{ credential }}</code>
        <p>仅向本店核销员出示，2 分钟内有效。重新获取后旧凭证失效。</p>
      </div>
      <p v-if="error" class="form-error" role="alert">{{ error }}</p>
    </div>
  `,
};

export const MerchantRedeem = {
  props: { api: { type: Function, required: true } },
  data() {
    return { shops: [], open: false, shopId: "", token: "", busy: false, error: "", notice: "" };
  },
  mounted() {
    this.loadShops();
  },
  beforeDestroy() {
    this.lookup?.abort();
    this.reset();
  },
  methods: {
    async loadShops() {
      this.lookup?.abort();
      const request = new AbortController();
      this.lookup = request;
      try {
        const { data } = await this.api("/merchant/shops", { signal: request.signal });
        if (!request.signal.aborted) this.shops = (data || []).filter((shop) => validId(shop?.id));
      } catch {
        // 授权不明时不提供核销入口，仍可使用本人订单。
        if (!request.signal.aborted) this.shops = [];
      }
    },
    reset() {
      this.activeRequest?.abort();
      this.activeRequest = null;
      this.token = "";
      this.shopId = "";
      this.busy = false;
      this.notice = "";
      this.error = "";
    },
    toggle() {
      this.reset();
      this.open = !this.open && this.shops.length > 0;
      if (this.open && this.shops.length === 1) this.shopId = String(this.shops[0].id);
    },
    async redeem() {
      if (this.busy || !this.open) return;
      this.error = "";
      this.notice = "";
      const shopId = this.shopId.trim();
      const token = this.token.trim();
      if (!this.shops.some((shop) => String(shop.id) === shopId) || !CREDENTIAL.test(token)) {
        this.error = "请核对店铺编号和顾客出示的 43 位凭证。";
        return;
      }
      // 登录身份由请求头提供。只有服务端能确认当前核销员有权操作这家店，
      // 以及凭证是否属于本店、是否已用或已过期。提交后立即清空输入框。
      this.token = "";
      this.busy = true;
      const controller = new AbortController();
      this.activeRequest = controller;
      try {
        await this.api("/voucher-order/redeem", {
          method: "POST",
          body: { shopId, token },
          signal: controller.signal,
        });
        if (!controller.signal.aborted) this.notice = "核销成功";
      } catch {
        // 未收到明确结果时先核对订单。禁止直接显示服务端返回的原始凭证或用户信息。
        if (!controller.signal.aborted) {
          this.error = "未能确认核销结果，请核对店铺权限和订单状态后再试。";
        }
      } finally {
        if (this.activeRequest === controller) {
          this.activeRequest = null;
          this.busy = false;
        }
      }
    },
  },
  template: `
    <section v-if="shops.length" class="merchant-redeem">
      <button type="button" class="text-button" @click="toggle" :disabled="busy"
        :aria-expanded="String(open)" aria-controls="merchant-redeem-form">
        <i class="el-icon-check" aria-hidden="true"></i>{{ open ? '收起商家核销' : '商家核销' }}
      </button>
      <form v-if="open" id="merchant-redeem-form" autocomplete="off" @submit.prevent="redeem"
        @input="notice = ''; error = ''">
        <p>仅限本店核销员使用。确认店铺与顾客凭证无误后再核销，核销后无法退款。</p>
        <div class="voucher-controls">
          <label>授权店铺
            <select v-model="shopId" :disabled="busy" required @change="token = ''">
              <option disabled value="">请选择核销门店</option>
              <option v-for="shop in shops" :key="shop.id" :value="String(shop.id)">{{ shop.name }}（{{ shop.id }}）</option>
            </select>
          </label>
          <label>核销凭证<input v-model="token" autocomplete="off" spellcheck="false" placeholder="请输入顾客出示的 43 位凭证"
            autocapitalize="off" :disabled="busy" required></label>
          <button class="button primary small" type="submit" :disabled="busy">
            {{ busy ? '正在核销…' : '确认核销' }}
          </button>
        </div>
        <p v-if="error" class="form-error" role="alert">{{ error }}</p>
        <p v-if="notice" role="status">{{ notice }}</p>
      </form>
    </section>
  `,
};
