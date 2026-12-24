// 券的在售、准入、本人持有和当餐适用性分别由 Java 判断。页面只格式化已核实的字段。
const kinds = { ordinary: "普通券", timed: "限时券", unknown: "优惠券" };
const ownership = {
  unconfirmed: "未查到本人持有凭据", unknown: "本人持有情况待核实", held: "本人已持有",
  unpaid: "待支付", used: "已使用", refunding: "退款中", refunded: "已退款", cancelled: "已取消",
};
const use = { yes: "当餐适用", no: "当餐不适用", unknown: "当餐适用性待核实" };
const admission = { open: "入口开放", closed: "入口关闭", unknown: "入口待核实" };
const text = value => typeof value === "string" ? value.trim() : "";
const label = (group, key) => Object.hasOwn(group, key) ? group[key] : group.unknown;
const checkedAt = new Intl.DateTimeFormat("zh-CN", {
  month: "numeric", day: "numeric", hour12: false, hour: "2-digit", minute: "2-digit",
  second: "2-digit", timeZone: "Asia/Shanghai",
});

export function validId(value) {
  if (typeof value !== "string" && !Number.isSafeInteger(value)) return false;
  const id = String(value);
  return /^[1-9]\d{0,18}$/.test(id) && (id.length < 19 || id <= "9223372036854775807");
}

export function yuan(cents) {
  if (cents == null) return "";
  if (!Number.isSafeInteger(cents) || cents < 0) throw Error("Invalid amount");
  const digits = String(cents).padStart(3, "0");
  return "¥" + digits.slice(0, -2) + (cents % 100 ? "." + digits.slice(-2) : "");
}

export function vouchersFor(card) {
  if (card.vouchers == null) return null;
  if (!Array.isArray(card.vouchers)) throw Error("Invalid voucher list");
  return card.vouchers.map(v => {
    if (!validId(v?.id) || !validId(v.shopId) || String(v.shopId) !== String(card.shopId)) {
      throw Error("Invalid voucher reference");
    }
    const time = Date.parse(v.asOf);
    const checkoutEnabled = v.checkoutEnabled === true && v.kind === "ordinary" && v.admission === "open"
      && Number.isSafeInteger(v.payCents) && v.payCents >= 0 && Number.isSafeInteger(v.faceCents)
      && v.faceCents > 0 && v.faceCents >= v.payCents && !!text(v.title) && Number.isFinite(time);
    const priced = v.applicability === "yes" && v.spendCents != null && v.topUpCents != null;
    return {
      id: String(v.id), title: text(v.title) || "优惠券", subTitle: text(v.subTitle), kind: label(kinds, v.kind),
      checkoutEnabled, payCents: v.payCents, faceCents: v.faceCents,
      rules: text(v.rules), version: text(v.rulesVersion), time: Number.isFinite(time) ? checkedAt.format(time) : "",
      price: v.payCents === 0 ? "免费领" : yuan(v.payCents), face: yuan(v.faceCents),
      gate: label(admission, v.admission), gateNote: text(v.admissionReason),
      use: label(use, v.applicability), useNote: text(v.useReason),
      owned: v.ownership === "unchecked" ? "" : label(ownership, v.ownership),
      historical: v.ownership === "held" ? yuan(v.historicalCents) : "",
      topUp: priced ? yuan(v.topUpCents) : "", spend: priced ? yuan(v.spendCents) : "",
      saving: priced && v.savingCents >= 0 ? yuan(v.savingCents) : "",
      url: "/shop-detail.html?id=" + card.shopId + "#voucher-" + v.id,
    };
  });
}

// 不跨门店重排，更不能把失效的券号重新解释成第几张。
export function voucherSummary(data, rows) {
  const { selectedVoucherId, bestVoucherId, selectedShopId, coverage } = data;
  if ([selectedVoucherId, bestVoucherId].some(id => id != null && !validId(id))) {
    throw Error("Invalid voucher id");
  }
  const ids = new Set();
  for (const row of rows) {
    for (const v of row.vouchers || []) {
      if (ids.has(v.id)) throw Error("Duplicate voucher");
      ids.add(v.id);
      v.selected = v.id === String(selectedVoucherId);
      v.best = v.id === String(bestVoucherId) && !!v.spend;
      if (v.selected && row.id !== String(selectedShopId)) throw Error("Wrong shop");
    }
  }
  if (selectedVoucherId != null && !ids.has(String(selectedVoucherId))) throw Error("Unknown voucher");
  let scope = "";
  if (coverage) {
    const { planned, checked, eligibleOnPage } = coverage;
    if (![planned, checked, eligibleOnPage].every(n => Number.isInteger(n) && n >= 0 && n <= 20)
        || checked > planned) throw Error("Invalid coverage");
    scope = "本次核券 " + checked + " / " + planned + " 家";
    if (coverage.scope === "page") scope += "，本页符合条件 " + eligibleOnPage + " 家";
  }
  return { scope, bill: yuan(data.billCents) };
}

export const GuideVouchers = {
  props: {
    shop: { type: Object, required: true }, number: { type: Number, required: true },
    focused: Boolean, bill: String,
  },
  data: () => ({ amount: "" }),
  computed: {
    hasCheckout() { return this.shop.vouchers?.some(v => v.checkoutEnabled); },
    validAmount() {
      return /^(?:0|[1-9]\d{0,5})(?:\.\d{1,2})?$/.test(this.amount) && /[1-9]/.test(this.amount);
    },
  },
  methods: {
    ask(question) { this.$emit("ask", "第" + this.number + "家" + question); },
    compare() { if (this.validAmount) this.ask("整单" + this.amount + "元"); },
  },
  template: `
    <section class="cl-guide-vouchers" :aria-label="shop.name + '优惠券'">
      <button v-if="shop.vouchers == null" class="cl-guide-check" :aria-label="'查看' + shop.name + '的优惠券'"
        @click="ask('有券吗')">
        <i class="el-icon-ticket" aria-hidden="true"></i>查本店优惠券
      </button>
      <p v-else-if="!shop.vouchers.length">本次未查到符合条件的券</p>
      <details v-else :open="focused">
        <summary>本店在售券 · {{ shop.vouchers.length }} 张</summary>
        <article v-for="(v, i) in shop.vouchers" :key="v.id" class="cl-guide-voucher"
          :data-voucher="v.id" :class="{ 'cl-guide-chosen': v.selected || v.best }">
          <div class="cl-guide-voucher-title">
            <b>{{ i + 1 }} · {{ v.title }}</b>
            <span v-if="v.selected">已选中</span>
            <span v-else-if="v.best">已核实方案中更省</span>
          </div>
          <p class="cl-guide-price">
            <strong v-if="v.price">{{ v.price }}</strong>
            <span v-if="v.face">面额 {{ v.face }}</span>
            <span>{{ v.kind }}</span>
          </p>
          <p v-if="v.subTitle">{{ v.subTitle }}</p>
          <p>{{ v.gate }}<template v-if="v.gateNote"> · {{ v.gateNote }}</template></p>
          <p>{{ v.use }}<template v-if="v.useNote"> · {{ v.useNote }}</template></p>
          <p v-if="v.owned" data-private>{{ v.owned }}<template v-if="v.historical"> · 原购券成本 {{ v.historical }}</template></p>
          <p v-if="v.spend && bill" class="cl-guide-estimate" data-private>
            到店补差 {{ v.topUp }} · 预计新增支出 <b>{{ v.spend }}</b>
            <template v-if="v.saving"> · 比不用券省 {{ v.saving }}</template>
          </p>
          <p v-if="v.rules" class="cl-guide-rule">商家规则 · {{ v.rules }}</p>
          <p class="cl-guide-source">站内查券<template v-if="v.time"> · {{ v.time }}（北京时间）</template>
            <template v-if="v.version"> · 规则 {{ v.version }}</template>
          </p>
          <div class="cl-guide-voucher-actions">
            <a :href="v.url" :aria-label="'去原页查看' + v.title">去原页查看<i class="el-icon-arrow-right" aria-hidden="true"></i></a>
            <button @click="$emit('action', {type:'diagnose_voucher', voucherId:v.id})">查这张券的进度</button>
          </div>
          <button v-if="v.checkoutEnabled" type="button" class="cl-guide-checkout-start"
            @click="$emit('checkout', { shop, voucher:v })">
            {{ v.payCents ? '核对购买' : '核对免费领取' }}
          </button>
        </article>
        <p v-if="hasCheckout" class="cl-guide-source">请在确认卡上核对普通券的使用条件。付费券需另到原站付款。</p>
        <p v-else class="cl-guide-source">仅提供查询和估算，领取与购买请到原页确认。</p>
        <div class="cl-guide-pages">
          <button @click="ask('现在能抢吗')">现在能抢吗</button>
          <button @click="ask('我有券吗')">我有吗</button>
          <button @click="ask('这顿能用吗')">这顿能用吗</button>
        </div>
        <div class="cl-guide-bill" data-private>
          <label>整单 ¥<input v-model.trim="amount" inputmode="decimal" autocomplete="off" maxlength="10"
            placeholder="预计消费" :aria-label="shop.name + '整单金额（元）'" @keydown.enter.prevent="compare"></label>
          <button :disabled="!validAmount" @click="compare">比较单券</button>
        </div>
        <p v-if="amount && !validAmount">请填 0.01 至 999999.99 元，最多两位小数。</p>
      </details>
    </section>`,
};
