// 默认关闭。后端未配置、请求失败或误返回字符串 "true" 时均不展示支付入口。
// 按钮显隐只用于页面交互，接口仍须独立检查登录身份、订单归属和渠道开关。
export async function readSandboxEnabled(api, signal) {
  try {
    const result = await api("/voucher-order/pay/sandbox/enabled", { signal });
    return result.data === true;
  } catch {
    return false;
  }
}

export function safeSandboxUrl(raw) {
  // 链接包含后端生成的签名。按浏览器实际解析的主机名做精确匹配，
  // 排除生产网关、相似域名、夹带账号的 URL 以及非标准端口。
  if (typeof raw !== "string" || !raw.startsWith("https://") || /[\s\\]/.test(raw)) return "";
  try {
    const url = new URL(raw);
    const sandboxHosts = ["openapi-sandbox.dl.alipaydev.com", "openapi.alipaydev.com"];
    if (!sandboxHosts.includes(url.hostname) || url.username || url.password ||
        url.port || url.hash || url.pathname !== "/gateway.do") return "";
    const signatures = url.searchParams.getAll("sign");
    if (signatures.length !== 1 || !signatures[0].trim()) return "";
    // 这里只核对跳转目标与必填字段，不重新排序、编码或改写签名参数。
    // 是否真正付款由后端验签通知或主动查单决定。
    return raw;
  } catch {
    return "";
  }
}

export const SandboxPayment = {
  props: {
    order: { type: Object, required: true },
    api: { type: Function, required: true },
    enabled: Boolean,
  },
  data() {
    return { busy: false, link: "", error: "", notice: "" };
  },
  computed: {
    available() {
      // 仅在本人付费订单待支付时提供操作。长订单号始终按十进制字符串传递。
      const id = this.order.order_id;
      return this.enabled === true && this.order.status === 1 &&
        Number(this.order.pay_cents) > 0 && /^[1-9]\d{0,18}$/.test(String(id)) &&
        (typeof id === "string" || Number.isSafeInteger(id));
    },
  },
  watch: {
    // 刷新列表时原付款链接可能已过期，不能拿旧链接继续操作新状态的订单。
    order() {
      this.resetPayment();
    },
    enabled() {
      this.resetPayment();
    },
  },
  beforeDestroy() {
    this.resetPayment();
  },
  methods: {
    resetPayment() {
      this.activeRequest?.abort();
      this.activeRequest = null;
      this.link = "";
      this.error = "";
      this.notice = "";
      this.busy = false;
    },
    async submit(checking) {
      if (!this.available || this.busy) return;
      this.resetPayment();
      const controller = new AbortController();
      this.activeRequest = controller;
      this.busy = true;
      try {
        // 金额、商户号和签名全部由后端处理，前端只指明操作对应的订单号。
        const path = "/voucher-order/" + this.order.order_id + "/pay/sandbox";
        const result = await this.api(checking ? path + "/query" : path, {
          method: "POST",
          signal: controller.signal,
        });
        if (controller.signal.aborted || !this.available) return;
        if (checking) {
          // 查单后重新读取订单列表。既不按跳转结果更新状态，也不自行给用户发券。
          this.$emit("refresh");
        } else {
          this.link = safeSandboxUrl(result.data);
          if (!this.link) {
            this.error = "付款链接不符合沙箱要求，已阻止跳转。";
            return;
          }
          this.notice = "仅用沙箱买家账号支付。完成后返回此页，点击「沙箱查单」。";
        }
      } catch {
        // 避免把渠道原始报错中的商户信息、完整签名链接展示在页面。
        if (!controller.signal.aborted) {
          this.error = checking
            ? "暂未确认付款结果，请稍后再次查单，勿重复付款。"
            : "暂时无法生成沙箱链接，请先查单或稍后重试。";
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
    <div v-if="available" class="sandbox-payment">
      <button v-if="!link" type="button" class="button primary small"
        :disabled="busy" @click="submit(false)">沙箱支付</button>
      <a v-else class="button primary small" :href="link" target="_blank"
        rel="noopener noreferrer" referrerpolicy="no-referrer">打开支付宝沙箱</a>
      <button type="button" class="button outline small" :disabled="busy"
        @click="submit(true)">沙箱查单</button>
      <span v-if="error" class="form-error" role="alert">{{ error }}</span>
      <span v-else role="status">{{ busy ? '正在请求沙箱…' : notice || '仅供沙箱测试，不使用真实账号。' }}</span>
    </div>
  `,
};
