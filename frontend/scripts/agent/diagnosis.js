import { orderStatusName } from "../order-history.js";
import { reservationMessages } from "../reservation.js";
import { validId, yuan } from "./vouchers.js";

// 只解释 Java 已核实的状态。金额是下单时的快照，不可从当前券价推断是否扣款。
const states = { UNPAID: 1, PAID: 2, USED: 3, CANCELLED: 4, REFUNDING: 5, REFUNDED: 6 };
const admission = { ...reservationMessages, NONE: "普通券无需抢券受理。", UNKNOWN: "受理情况待核实。" };
const kinds = { order: "订单", request: "回执" };
const checkedAt = new Intl.DateTimeFormat("zh-CN", {
  year: "numeric", month: "numeric", day: "numeric", hour: "2-digit", minute: "2-digit", second: "2-digit",
  hour12: false, timeZone: "Asia/Shanghai",
});
const idValid = id => typeof id === "string" && validId(id);
const nonempty = text => typeof text === "string" && text.trim() !== "";

function reference(item) {
  if (!item || !Object.hasOwn(kinds, item.kind) || !idValid(item.id)) throw Error("Invalid record");
  return { id: item.id, kind: kinds[item.kind], action: item.kind === "order"
    ? { type: "diagnose_order", orderId: item.id }
    : { type: "diagnose_request", requestId: item.id } };
}

function detail(row) {
  const ref = reference(row);
  const { voucherId, order, payment, environment, progressId, amountCents, history } = row;
  if (!idValid(voucherId) || !Object.hasOwn(admission, row.admission)
      || !(Object.hasOwn(states, order) || order === "NONE" || order === "UNKNOWN")
      || ![payment, environment, history].every(nonempty)
      || (progressId != null && progressId !== ref.id)) throw Error("Invalid diagnosis");
  const url = progressId ? "/orders.html?request=" + progressId
    : row.kind === "order" ? "/orders.html?order=" + ref.id : null;
  // 受理成功而订单不可核实，不能直接套用原页“订单已生成”的提示。
  const missing = order === "NONE" || order === "UNKNOWN";
  const outcome = row.admission === "SUCCESS" && missing
    ? "受理记录显示成功，对应订单仍待核实。" : admission[row.admission];
  return {
    ...ref, voucherId, payment, environment, history, url, amount: yuan(amountCents),
    link: progressId ? "查看抢券进度" : "查看原订单",
    admission: outcome,
    order: order === "NONE" ? "暂未查到订单" : orderStatusName(states[order]),
  };
}

export function readDiagnosis(data) {
  if (data.diagnosis == null) return null;
  const { candidates, records } = data.diagnosis;
  const when = Date.parse(data.asOf);
  if (!Number.isFinite(when) || !Array.isArray(candidates) || !Array.isArray(records)
      || (candidates.length && records.length) || data.cards?.length
      || !["ok", "partial", "clarify"].includes(data.status)) throw Error("Invalid diagnosis result");
  const choices = candidates.map(row => {
    const ref = reference(row);
    if (!nonempty(row.label)) throw Error("Invalid choice");
    return { ...ref, label: row.label, showId: !row.label.split(" ").includes(ref.id) };
  });
  if (new Set(choices.map(c => c.kind + c.id)).size !== choices.length) throw Error("Duplicate choice");
  return { choices, records: records.map(detail), checked: checkedAt.format(when) };
}

export const GuideDiagnosis = {
  props: { result: Object },
  data: () => ({ type: "request", id: "", second: "" }),
  computed: {
    valid() { return idValid(this.id) && (!this.second || idValid(this.second)); },
    expanded() { return !this.result || !(this.result.choices.length || this.result.records.length); },
  },
  methods: {
    reset() { this.second = this.id = ""; },
    submit() {
      if (!this.valid) return;
      if (this.type === "voucher") this.$emit("action", { type: "diagnose_voucher", voucherId: this.id });
      else if (this.type === "order") this.$emit("action", { type: "diagnose_order", orderId: this.id });
      else if (this.second) this.$emit("action", {
        type: "compare_requests", requestId: this.id, secondRequestId: this.second,
      });
      else this.$emit("action", { type: "diagnose_request", requestId: this.id });
    },
  },
  template: `
    <section class="cl-guide-diagnosis" aria-label="本人记录核对" data-private>
      <template v-if="result">
        <p class="cl-guide-source">本站核对于 {{ result.checked }}（北京时间）</p>
        <div v-if="result.choices.length" class="cl-guide-choices">
          <button v-for="choice in result.choices" :key="choice.kind + choice.id" @click="$emit('action', choice.action)">
            <b>{{ choice.label }}</b><span v-if="choice.showId">{{ choice.kind }}号 {{ choice.id }}</span>
          </button>
        </div>
        <article v-for="(row, n) in result.records" :key="n" class="cl-guide-record">
          <h3>{{ row.kind }}号 {{ row.id }}</h3>
          <p class="cl-guide-source">券号 {{ row.voucherId }}</p>
          <dl>
            <dt>受理</dt><dd>{{ row.admission }}</dd>
            <dt>订单</dt><dd>{{ row.order }}<span v-if="row.amount"> · 下单金额 {{ row.amount }}</span></dd>
            <dt>付款</dt><dd><b>{{ row.environment }}</b> {{ row.payment }}</dd>
            <dt>流水</dt><dd>{{ row.history }}</dd>
          </dl>
          <div class="cl-guide-pages">
            <a v-if="row.url" :href="row.url">{{ row.link }} <i class="el-icon-arrow-right" aria-hidden="true"></i></a>
            <button @click="$emit('action', row.action)">重新核对</button>
          </div>
        </article>
      </template>
      <details :open="expanded" class="cl-guide-lookup">
        <summary>按回执、订单或券号核对</summary>
        <p class="cl-guide-muted">仅查本人记录，编号只交给本站核对。没有回执时，可以在店铺的券卡上直接查进度。</p>
        <div class="cl-guide-switches">
          <div role="group" aria-label="编号类型">
            <button v-for="(label, key) in {request:'回执号',order:'订单号',voucher:'券号'}" :key="key"
              :aria-pressed="String(type === key)" @click="type = key; reset()">{{ label }}</button>
          </div>
        </div>
        <input v-model.trim="id" inputmode="numeric" autocomplete="off" spellcheck="false" aria-label="要核对的编号"
          placeholder="请输入完整编号" @keydown.enter.prevent="submit">
        <input v-if="type === 'request'" v-model.trim="second" inputmode="numeric" autocomplete="off" spellcheck="false"
          aria-label="第二份回执号" placeholder="第二份回执号（可选）" @keydown.enter.prevent="submit">
        <p v-if="(id || second) && !valid" role="status">请确认编号是有效的正整数，最多 19 位。</p>
        <button class="cl-guide-verify" :disabled="!valid" @click="submit">{{ second ? '核对两份回执' : '核对编号' }}</button>
      </details>
    </section>`,
};
