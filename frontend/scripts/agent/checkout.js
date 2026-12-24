import { createApi } from "../api.js";
import { orderStatusName } from "../order-history.js";
import { validId, yuan } from "./vouchers.js";

const key = id => typeof id === "string" && /^[a-f0-9]{32}$/.test(id);
const expiry = new Intl.DateTimeFormat("zh-CN", {
  timeZone: "Asia/Shanghai", hourCycle: "h23", hour: "2-digit", minute: "2-digit", second: "2-digit",
});
const changedOffer = "券信息已变动或核对已过期，请重新查券。";
const uncertain = "结果尚未核实。请按本次记录查询，或到我的订单核对，暂勿再次领取或购买。";

// 历史订单读自己的快照。回查只说明当前状态，不把旧单或回包丢失的订单说成刚刚新建。
function receipt(data, quote) {
  if (!["created", "existing", "replay"].includes(data?.outcome)
      || !validId(data.orderId) || !Number.isInteger(data.status) || data.status < 1 || data.status > 6
      || (data.title != null && typeof data.title !== "string")
      || (data.payCents != null && (!Number.isSafeInteger(data.payCents) || data.payCents < 0))) return null;
  const free = data.payCents === 0;
  let heading = data.outcome === "existing" ? "已有订单，本次未新建" : "已查到原订单";
  if (data.outcome === "created" && quote) {
    if (data.payCents !== quote.payCents || data.title?.trim() !== quote.title
        || data.status !== (free ? 2 : 1)) return null;
    heading = free ? "免费券已领取，未扣款" : "已创建待支付订单";
  }
  return {
    state: "done", heading, title: data.title?.trim() || "普通券订单", amount: yuan(data.payCents),
    status: orderStatusName(data.status), unpaid: data.status === 1,
    url: "/orders.html?order=" + data.orderId,
  };
}

// 每个助手实例各自持有凭据。仅经本站 Java 专用接口交付，不进入 Vue 数据、对话、进度或持久存储。
export function createCheckout(session, active) {
  const api = createApi({
    tokenProvider: session, onUnauthorized() {},
    fetchImpl: (url, options) => fetch(url, { ...options, mode: "same-origin", redirect: "error" }),
  });
  let request, timer, draft, pending, trigger;

  function reset(vm, forget = false) {
    clearTimeout(timer);
    request?.abort();
    request = draft = trigger = null;
    if (forget) pending = null;
    vm.checkout = null;
    vm.hasReceipt = !!pending;
  }

  function show(vm, card) {
    vm.checkout = card;
    vm.settings = false;
    vm.hasReceipt = !!pending;
    vm.$nextTick(() => vm.$refs.checkout?.focus());
  }

  function unavailable(vm, text) {
    draft = null;
    show(vm, { state: "unavailable", heading: "无法继续确认", message: text });
  }

  function unresolved(vm) {
    show(vm, { state: "unknown", heading: "待核实", message: uncertain });
  }

  function back(vm) {
    const previous = trigger;
    reset(vm);
    vm.$nextTick(() => {
      const button = previous && vm.$refs.body?.querySelector(
        '[data-voucher="' + previous.id + '"] .cl-guide-checkout-start');
      (button || vm.$refs.draft || vm.$refs.close).focus();
    });
  }

  async function post(vm, send, onSuccess) {
    const confirming = vm.checkout.state === "sending";
    const controller = request = new AbortController();
    const live = () => request === controller && active(vm);
    try {
      const result = await send({ quiet: true, signal: controller.signal });
      if (live()) {
        if (result.success !== true) throw Error("Invalid envelope");
        onSuccess(result.data);
      }
    } catch (error) {
      if (!live()) return;
      if ([401, 403].includes(error.status)) {
        pending = null;
        unavailable(vm, "当前登录或权限无法核实。请重新登录并到我的订单核对。");
      } else if (error.status === 409 && !confirming) {
        pending = null;
        unavailable(vm, changedOffer);
      } else if (pending) {
        // 断网、超时、并发冲突及结果不明时，仅保留原键，绝不重发确认。
        unresolved(vm);
      } else {
        unavailable(vm, "暂时无法核对普通券，仍可前往原页查看。");
      }
    } finally {
      if (request === controller) request = null;
    }
  }

  function begin(vm, context, { shop, voucher }) {
    if (!active(vm) || vm.checkout || vm.locked || request) return;
    if (pending) return unresolved(vm);
    const source = vm.shops;
    const belongs = () => source && vm.shops === source && source.listVersion
      && source.listVersion === vm.listVersion && source.rows.includes(shop)
      && shop.vouchers?.includes(voucher) && voucher.checkoutEnabled === true;
    if (!context || !belongs()) return;
    const body = { clientTurnId: source.clientTurnId, sessionId: context.sessionId,
      version: context.expectedVersion, listVersion: source.listVersion, shopId: shop.id, voucherId: voucher.id };
    trigger = voucher;
    show(vm, { state: "drafting", heading: "正在核对券信息…" });
    const send = options => api("/agent/checkout/draft", { method: "POST", body, ...options });
    return post(vm, send, data => {
      const matches = () => belongs() && source.listVersion === body.listVersion
        && source.clientTurnId === body.clientTurnId && shop.id === data.shopId && voucher.id === data.voucherId
        && shop.name === data.shopName?.trim() && voucher.title === data.title?.trim()
        && voucher.subTitle === (data.subTitle ?? "").trim()
        && voucher.rules === (data.rules ?? "").trim() && data.payCents === voucher.payCents
        && data.faceCents === voucher.faceCents;
      if (!key(data?.draftId) || !key(data?.idempotencyKey) || !key(data?.proof)
          || !Number.isSafeInteger(data.expiresAtMs) || data.expiresAtMs <= Date.now() || !matches()) {
        return unavailable(vm, changedOffer);
      }
      const { draftId, idempotencyKey, proof, expiresAtMs } = data;
      draft = { draftId, idempotencyKey, proof, expiresAtMs, matches };
      show(vm, { state: "review", heading: "请核对普通券", free: data.payCents === 0,
        title: voucher.title, subTitle: voucher.subTitle, shop: shop.name,
        price: yuan(data.payCents), face: yuan(data.faceCents),
        rules: voucher.rules, deadline: expiry.format(expiresAtMs) });
      timer = setTimeout(() => unavailable(vm, changedOffer), expiresAtMs - Date.now());
    });
  }

  function received(vm, data, quote) {
    const result = receipt(data, quote);
    if (!result) return unresolved(vm);
    pending = null;
    show(vm, result);
  }

  function confirm(vm, card) {
    if (!active(vm) || request || !draft || card !== vm.checkout || card.state !== "review") return;
    clearTimeout(timer);
    if (draft.expiresAtMs <= Date.now() || !draft.matches()) return unavailable(vm, changedOffer);
    const { draftId, idempotencyKey, proof } = draft;
    draft = null;
    pending = { draftId, idempotencyKey };
    show(vm, { state: "sending", heading: "正在提交，请勿重复操作…" });
    const body = { draftId, idempotencyKey, proof };
    const send = options => api("/agent/checkout/confirm", { method: "POST", body, ...options });
    return post(vm, send, data => received(vm, data, trigger));
  }

  function lookup(vm) {
    if (!active(vm) || !pending || request || vm.busy) return;
    show(vm, { state: "loading", heading: "正在核对订单…" });
    const send = options => api("/agent/checkout/result", { method: "POST", body: pending, ...options });
    return post(vm, send, data => received(vm, data));
  }

  return { begin, confirm, lookup, back, reset };
}

export const GuideCheckout = {
  props: { card: { type: Object, required: true } },
  template: `
    <section class="cl-guide-checkout" data-private aria-labelledby="cl-checkout-heading">
      <p class="cl-guide-muted">普通券 · 本人确认</p>
      <h3 id="cl-checkout-heading" aria-live="polite">{{ card.heading }}</h3>
      <template v-if="card.state === 'review'">
        <div class="cl-guide-ticket">
          <p>{{ card.shop }}</p>
          <h4>{{ card.title }}</h4>
          <p v-if="card.subTitle">{{ card.subTitle }}</p>
          <p class="cl-guide-price">
            <strong>{{ card.free ? '免费领取' : '售价 ' + card.price }}</strong>
            <span>面额 {{ card.face }}</span>
          </p>
          <p class="cl-guide-rule">商家规则 · {{ card.rules || '请向门店核实使用条件' }}</p>
        </div>
        <p>{{ card.free ? '确认后领取免费券，无需付款。' : '仅创建待支付订单。需另到原站付款。' }}</p>
        <p class="cl-guide-muted">请于北京时间 {{ card.deadline }} 前点击确认。文字回复无效。</p>
        <button class="cl-guide-checkout-primary" type="button" @click="$emit('confirm', card)">
          {{ card.free ? '确认免费领取' : '确认创建待支付订单' }}
        </button>
      </template>
      <template v-else-if="card.state === 'done'">
        <div class="cl-guide-ticket">
          <h4>{{ card.title }}</h4>
          <p>订单金额 {{ card.amount || '待核实' }} · {{ card.status }}</p>
        </div>
        <a class="cl-guide-checkout-primary" :href="card.url">
          {{ card.unpaid ? '去原站查看并付款' : '查看订单详情' }}
        </a>
      </template>
      <template v-else-if="card.message">
        <p>{{ card.message }}</p>
        <button v-if="card.state === 'unknown'" type="button" class="cl-guide-checkout-primary"
          @click="$emit('lookup')">查询本次结果</button>
      </template>
      <p v-else-if="card.state === 'drafting'">尚未提交订单。</p>
      <p v-else>如关闭窗口，已提交的操作仍可能完成。请到我的订单核对。</p>
      <div class="cl-guide-links">
        <button type="button" @click="$emit('back')">{{ card.state === 'review' ? '取消确认' : '返回助手' }}</button>
        <a href="/orders.html">我的订单</a>
      </div>
    </section>`,
};
