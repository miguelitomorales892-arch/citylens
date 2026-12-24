import { createApi } from "../api.js";
import { readLocation } from "../shop-recommendations.js";
import { GuideShops, readShops } from "./shops.js";
import { GuideDiagnosis, readDiagnosis } from "./diagnosis.js";
import { createCheckout, GuideCheckout } from "./checkout.js";
import { createNotes, GuideNotes } from "./notes.js";

const suggestion = "看看有哪些店铺分类";
const food = "找美食，评分至少4.5，人均100以内";
const dinner = "今晚九点还能吃饭，最好安静";
const nearby = "附近500米美食，评分至少4.5，人均120以内";
const personalized = "按我的偏好推荐";
const adjustments = { radiusMeters: "只放宽距离", maxPrice: "只提高人均" };
const shortcuts = [suggestion, food, dinner, nearby, personalized, "第二家在哪里", "下一页", "上一页", "重新查询",
  ...Object.values(adjustments)];
const labels = Object.freeze({
  ok: "已完成", partial: "部分结果", empty: "暂无结果", clarify: "需要补充",
  unavailable: "暂时不可用", refused: "无法代办", expired: "对话已失效",
});
const idPattern = /^[1-9]\d{0,18}$/;
const session = () => sessionStorage.getItem("token");
const emptyGrants = () => ({ location: false, profile: false });
const recordActions = new Set(["select_order", "recent_orders", "diagnose_order", "diagnose_request",
  "diagnose_voucher", "compare_requests"]);

function turnId() {
  // HTTP 本地部署下 randomUUID 可能不可用，使用同样来自浏览器安全随机源的 128 位随机数。
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  return Date.now() + "-" + Array.from(bytes, n => n.toString(16).padStart(2, "0")).join("");
}

function readCards(data) {
  if (!["ok", "partial"].includes(data.status)) return [];
  const cards = data.cards ?? [];
  if (!Array.isArray(cards) || !cards.every(card => card && idPattern.test(String(card.typeId))
    && typeof card.name === "string" && card.name.trim())) throw Error("Invalid categories");
  return cards.map(card => ({ id: String(card.typeId), name: card.name.trim() }));
}

function verifiedTime(value) {
  if (!value) return "";
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? "" : date.toLocaleTimeString("zh-CN", {
    hour12: false, hour: "2-digit", minute: "2-digit", timeZone: "Asia/Shanghai",
  });
}

function state() {
  return {
    logged: false, busy: false, view: "welcome", draft: "", question: "", progress: "",
    reply: "", cards: [], checked: "", orders: [], choosing: false, settings: false,
    grants: emptyGrants(), canClear: false, canCheck: false, shops: null,
    search: false, locateFailed: false, listVersion: null, needsPoint: false,
    diagnosis: null, checking: false, selectedOrder: false, checkout: null, hasReceipt: false,
    noteAccess: false, notePage: null,
  };
}

function mount(progressEnabled) {
  // 进度资源慢或暂不可用时，完整问答仍可立即使用。
  let watchProgress;
  if (progressEnabled) {
    import("./progress.js").then(module => { watchProgress = module.watchProgress; }).catch(() => {});
  }
  // 与首页 Vue 实例隔离。登录凭据只通过原站 API 封装发送到同源 Java。
  let owner = null, request = null, monitor = null;
  let context = null, pending = null, generation = 0;
  const api = createApi({ tokenProvider: session, onUnauthorized: () => {} });
  const checkout = createCheckout(session, vm => vm.logged && visible(vm));
  const notes = createNotes(session, vm => vm.logged && visible(vm));
  const host = document.createElement("div");
  document.body.append(host);

  function stop() {
    generation++;
    request?.abort();
    request = null;
  }
  function forget(vm, keepReceipt = false) {
    stop();
    notes.reset(vm);
    checkout.reset(vm, !keepReceipt);
    if (!vm.hasReceipt) owner = null;
    context = null;
    pending = null;
    Object.assign(vm, state(), { hasReceipt: vm.hasReceipt });
  }
  function changed(vm) {
    if (owner === session()) return false;
    forget(vm);
    vm.$refs.panel.close();
    return true;
  }
  function visible(vm) {
    return vm.$refs.panel.open && !document.hidden && !changed(vm);
  }
  function current(vm, stamp) {
    return stamp === generation && visible(vm);
  }
  function cancelOnLeave() {
    clearInterval(monitor);
    // 离开时清除草稿和本人展示。已确认但回包未到，保留同一登录下的补查入口。
    forget(guide, true);
    guide.$refs.panel.close();
  }
  function hideReplies(vm) {
    Object.assign(vm, { reply: "", cards: [], checked: "", question: "", progress: "", orders: [], choosing: false,
      shops: null, locateFailed: false, diagnosis: null, checking: false, selectedOrder: false });
  }
  function unavailable(vm, text) {
    hideReplies(vm);
    vm.view = "unavailable";
    vm.reply = text;
  }
  function expire(vm, text) {
    pending = null;
    context = null;
    Object.assign(vm, state(), { logged: true, view: "expired", reply: text, hasReceipt: vm.hasReceipt });
  }
  function error(vm, failure, privateTurn = false) {
    if (failure.authUnavailable) return unavailable(vm, failure.message);
    const { status } = failure;
    if (status === 401) {
      forget(vm);
      owner = session();
      vm.reply = "登录已过期，请重新登录。";
      return;
    }
    if (status === 409) return expire(vm, "对话已变更，请重新提问。");
    if (status === 404 && vm.canCheck) return expire(vm, "没有可确认的结果，请重新发起。");
    const messages = {
      400: "请换个问法，或在下方选择操作。",
      404: privateTurn ? "无法查看该记录。" : "助手暂未开放，仍可使用原站找店。",
      429: "提问太频繁了，稍后再试。",
    };
    unavailable(vm, messages[status] || "助手暂时无法响应，你可以直接浏览店铺。");
    vm.checking = privateTurn && status === 404;
  }

  function display(vm, data, turn) {
    if (!data || data.clientTurnId !== turn.id) throw Error("Unexpected turn");
    if (data.executionState === "expired") {
      expire(vm, "本轮已失效，请重新提问。");
      return true;
    }
    if (data.executionState === "processing") return false;
    if (data.executionState !== "completed" || !Object.hasOwn(labels, data.status)
        || data.status === "expired" || typeof data.text !== "string") throw Error("Invalid result");
    if (turn.type === "clear" && data.status === "ok") {
      context = pending = null;
      Object.assign(vm, state(), { logged: true, reply: "对话已清空。", hasReceipt: vm.hasReceipt });
      return true;
    }
    if (!data.sessionId || !Number.isInteger(data.version) || data.version < 0
        || (context && (context.sessionId !== data.sessionId || data.version < context.expectedVersion))) {
      throw Error("Invalid conversation version");
    }
    const diagnosis = readDiagnosis(data);
    const shops = diagnosis ? null : readShops(data, turn.source);
    const cards = shops || diagnosis || turn.source ? [] : readCards(data);
    const grants = { profile: data.grants?.profile === true, location: data.grants?.location === true };
    context = { sessionId: data.sessionId, expectedVersion: data.version };
    pending = null;
    const changing = turn.type === "grant" || turn.type === "revoke";
    vm.search = !!(shops || (changing && vm.search) || (turn.locate && data.status === "clarify"));
    vm.listVersion = !changing && shops?.listVersion ? shops.listVersion : null;
    if (turn.source && !shops) {
      vm.grants = grants;
      unavailable(vm, "这条原文已无法核对，可能已更新或不可见。请重新找店。");
      return true;
    }
    vm.needsPoint = !!(data.filters?.radiusMeters || data.filters?.sort === "distance"
      || (changing && vm.needsPoint));
    const reply = shops?.invalidComparison ? "这次对比未能核实，请从本页重新选择门店。" : data.text;
    Object.assign(vm, { view: data.status, reply, cards, grants,
      shops, canClear: true, canCheck: false, checked: verifiedTime(data.asOf),
      diagnosis, checking: !!diagnosis, selectedOrder: turn.type === "select_order" && data.status === "ok" });
    if (turn.source) vm.$nextTick(() => vm.$refs.body?.querySelector("#cl-guide-source")?.focus());
    return true;
  }

  async function submit(vm, payload, source) {
    const action = payload?.action;
    const interrupt = action?.type === "clear" || action?.type === "revoke";
    if (!vm.logged || changed(vm) || vm.checkout || vm.notePage || (!interrupt && vm.busy) || (!payload && !pending)) return;
    const clearing = action?.type === "clear";
    if (clearing && pending?.type === "clear" && vm.busy) return;
    const interrupted = clearing ? pending : null;
    // 续问可能尚未到达服务端，优先按已知会话清空，连同旧授权一起失效。
    // 只有尚无会话编号的首轮，或用户明确重试冲突的清空操作，才按轮次清空。
    if (interrupted && !context) {
      payload = { action: { type: "clear", targetTurnId: interrupted.id } };
    }
    stop();
    const stamp = generation;
    request = new AbortController();
    const signal = request.signal;
    const turn = payload ? { id: turnId(), type: action?.type, source, private: recordActions.has(action?.type) } : pending;
    const id = turn.id;
    const envelope = payload && { clientTurnId: id, ...(payload.action?.targetTurnId ? {} : context), ...payload };
    if (payload?.message) {
      if (vm.listVersion) envelope.listVersion = vm.listVersion;
      // 仅判断本次是否需要读取定位。具体筛选条件及授权始终由 Java 校验。
      turn.private = /订单|回执|受理|请求|付款|支付|退款|扣[了款钱]|抢[券到]|买过|核销|券号|券(?:编号|ID)?[：: ]*\d|这次抢|领到|重试|查询进度|刷新进度|到账|建单|下单/.test(payload.message);
      const skip = turn.private || payload.message === suggestion
        || /取消(?:距离|范围|半径)(?!锁定)|不限(?:距离|范围|半径)|不看附近/.test(payload.message);
      const comparing = vm.shops?.comparisonEnabled
        && (payload.message.replace(/\s/g, "").match(/第[0-9一二三四五六七八九十]{1,3}家/g)?.length ?? 0) >= 2;
      turn.locate = !skip && (vm.needsPoint || comparing
        || /附近|周边|周围|就近|距离|离我|定位|\d\s*(?:公|千)?米/.test(payload.message));
    }
    pending = turn;
    hideReplies(vm);
    // 仅显示本次查询，不把完整提问、订单、定位或对话写入本地存储。
    Object.assign(vm, { busy: true, canCheck: false, settings: false, canClear: true, view: "processing",
      draft: "", question: shortcuts.includes(payload?.message) ? payload.message : "" });
    vm.$nextTick(() => { if (vm.$refs.body) vm.$refs.body.scrollTop = 0; });
    try {
      if (envelope) {
        if (turn.locate && vm.grants.location) {
          vm.reply = "正在获取当前位置…";
          turn.locating = true;
          const point = await readLocation(navigator.geolocation);
          if (!current(vm, stamp)) return;
          turn.locating = false;
          vm.reply = "";
          if (point && vm.grants.location) envelope.location = point;
          else vm.locateFailed = true;
          if (vm.locateFailed && Object.values(adjustments).includes(payload.message)) {
            pending = null;
            vm.view = "clarify";
            vm.reply = "未调整条件。重新确认位置后，请按原条件查询。";
            return;
          }
        }
        try {
          const submitted = api("/agent/turns", { method: "POST", signal, body: envelope, quiet: true });
          const { profile, location } = vm.grants;
          const stopProgress = watchProgress && payload.message && !turn.private
            ? watchProgress(api, id, signal,
              () => current(vm, stamp) && pending === turn && vm.logged
                && profile === vm.grants.profile && location === vm.grants.location,
              text => { vm.progress = text; })
            : undefined;
          const reply = await submitted.finally(stopProgress);
          if (!current(vm, stamp)) return;
          if (reply.success !== true) throw Error("Invalid envelope");
          if (display(vm, reply.data, turn)) return;
        } catch (e) {
          if (!current(vm, stamp)) return;
          if (clearing && e.status === 409) {
            // 续问可能刚刚提交。只保留编号，用户再次点击清空时由服务端核实它仍是最后一轮。
            const retry = context && interrupted && interrupted.type !== "clear";
            expire(vm, retry ? "对话刚刚更新，尚未清空。请再次点击清空对话。"
              : "会话已变更或失效，无法确认已清空，请重新发起对话。");
            if (retry) pending = { id: interrupted.id, clearRetry: true };
            return;
          }
          // 业务拒绝和完整错误响应不重试。仅断线/超时补查，绝不自动重发 POST。
          if (e.status !== 0) {
            pending = null;
            throw e;
          }
        }
      }
      vm.canCheck = true;
      for (let n = 0; n < 2; n++) {
        if (envelope || n) await new Promise(resolve => setTimeout(resolve, n ? 1200 : 450));
        if (!current(vm, stamp)) return;
        const reply = await api("/agent/turns/" + id, { signal, quiet: true, timeoutMs: 3500 });
        if (!current(vm, stamp)) return;
        if (reply.success !== true) throw Error("Invalid envelope");
        if (display(vm, reply.data, turn)) return;
      }
      vm.reply = "还在处理，可以稍后查看进度。";
    } catch (e) {
      if (current(vm, stamp)) error(vm, e, turn.private);
    } finally {
      if (current(vm, stamp)) {
        vm.busy = false;
        vm.canCheck = !!pending && !pending.clearRetry;
        vm.canClear = !!(context || pending);
      }
    }
  }

  async function loadOrders(vm) {
    if (!vm.logged || vm.busy || vm.checkout || pending || changed(vm)) return;
    stop();
    const stamp = generation;
    request = new AbortController();
    const signal = request.signal;
    hideReplies(vm);
    Object.assign(vm, { busy: true, settings: false, choosing: true, view: "orders" });
    try {
      // 独立读本人订单，不带入对话、授权或定位，也不替换当前会话。
      const clientTurnId = turnId();
      const result = await api("/agent/turns", { method: "POST", signal, quiet: true,
        body: { clientTurnId, action: { type: "order_options" } } });
      if (!current(vm, stamp)) return;
      const reply = result.data;
      if (result.success !== true || reply?.clientTurnId !== clientTurnId
          || reply.executionState !== "completed" || reply.status !== "ok"
          || !Array.isArray(reply.cards)) throw Error("Order list unavailable");
      vm.orders = reply.cards.filter(o => idPattern.test(String(o?.order_id)))
        .map(o => ({ id: String(o.order_id), title: String(o.title || "优惠券") }));
    } catch (e) {
      if (current(vm, stamp)) error(vm, e);
    } finally {
      if (current(vm, stamp)) vm.busy = false;
    }
  }

  const guide = new Vue({
    el: host,
    components: { GuideShops, GuideDiagnosis, GuideCheckout, GuideNotes },
    data: state,
    computed: {
      label() { return labels[this.view] || ""; },
      locked() { return this.busy || this.canCheck || !!this.checkout || !!this.notePage; },
      mayAsk() { return !this.locked && !!this.draft.trim(); },
    },
    methods: {
      open() {
        const token = session();
        if (owner !== token) forget(this);
        owner = token;
        this.logged = !!token;
        this.$refs.panel.showModal();
        clearInterval(monitor);
        monitor = setInterval(() => changed(this), 250);
        this.$nextTick(() => this.$refs.close.focus({ preventScroll: true }));
      },
      close() {
        stop();
        notes.reset(this);
        checkout.reset(this);
        clearInterval(monitor);
        hideReplies(this);
        // 定位期间尚未发出 POST，此时关闭无需补查，也不能丢掉上次已确认的会话。
        if (pending?.locating) pending = null;
        Object.assign(this, { draft: "", settings: false, busy: false, canCheck: !!pending && !pending.clearRetry,
          view: pending && !pending.clearRetry ? "processing" : "welcome" });
        this.$refs.launch.focus({ preventScroll: true });
      },
      ask() { if (this.mayAsk) submit(this, { message: this.draft.trim() }); },
      permissions() {
        if (!this.logged || changed(this)) return;
        this.settings = !this.settings;
        if (this.settings) notes.probe(this);
        else notes.reset(this);
      },
      manageNotes() {
        if (this.locked || !this.noteAccess || !this.settings || changed(this)) return;
        this.settings = false;
        notes.open(this);
      },
      noteList(before) { notes.list(this, before); },
      noteChange(item) {
        if (item?.approved && this.notePage?.items.includes(item) && this.shops?.notes) {
          hideReplies(this);
          this.view = "welcome";
          this.listVersion = null;
        }
        notes.change(this, item);
      },
      noteBack() {
        notes.reset(this);
        this.$nextTick(() => this.$refs.permissions?.focus());
      },
      reviewVoucher(selection) { checkout.begin(this, context, selection); },
      confirmVoucher(card) { checkout.confirm(this, card); },
      lookupVoucher() { checkout.lookup(this); },
      dismissVoucher() { checkout.back(this); },
      suggest() { submit(this, { message: suggestion }); },
      request(message) { if (!this.locked) submit(this, { message }); },
      compare({ source, picks }) {
        // 勾选只属于眼前这份名单。仍由 Java 解释原序号，不传店号、排名或展示内容。
        if (this.locked || !source?.comparisonEnabled || source !== this.shops
            || !this.listVersion || source.listVersion !== this.listVersion
            || !Array.isArray(picks) || picks.length < 2 || picks.length > 3
            || new Set(picks).size !== picks.length
            || !picks.every(n => Number.isInteger(n) && n >= 1 && n <= source.rows.length)) return;
        const names = picks.map(n => "第" + n + "家");
        this.request("对比" + names.slice(0, -1).join("、") + "和" + names.at(-1));
      },
      adjust(choice) {
        // 旧按钮在刷新后即使字段相同也无效。只发送固定指令，具体数值由 Java 按本轮版本复核。
        if (!this.listVersion || this.listVersion !== this.shops?.listVersion
            || !this.shops.alternatives.includes(choice)) return;
        this.request(adjustments[choice.field]);
      },
      dismissAlternatives() {
        if (!this.shops) return;
        this.shops.alternatives = [];
        this.$nextTick(() => this.$refs.draft?.focus());
      },
      source({ number, key }) {
        // 只提交当前名单中的序号。不把笔记编号、原文或快照信息发给模型。
        if (!this.locked && this.listVersion) submit(this, { message: "第" + number + "家有依据吗" }, key);
      },
      food() { this.request(food); },
      dinner() { this.request(dinner); },
      nearby() { this.request(nearby); },
      personalized() { this.request(personalized); },
      action(action) { submit(this, { action }); },
      ordersForMe() { loadOrders(this); },
      check() { submit(this); },
      toggle(scope) { this.action({ type: this.grants[scope] ? "revoke" : "grant", scope }); },
      submitKey(event) {
        if (!event.isComposing && !event.shiftKey && event.key === "Enter" && event.keyCode !== 229) {
          event.preventDefault();
          this.ask();
        }
      },
    },
    template: `
      <div class="cl-guide">
        <button ref="launch" class="cl-guide-launch" aria-label="打开觅城助手"
          aria-haspopup="dialog" @click="open">
          <svg width="23" height="23" viewBox="0 0 24 24" fill="none" stroke="currentColor"
            stroke-linejoin="round" stroke-linecap="round" stroke-width="1.75" aria-hidden="true">
            <path d="M12 3H9a7 7 0 0 0-7 7v2c0 3 2 4.8 4 5.9V22l6-3h3a7 7 0 0 0 7-7v-1"/>
            <path d="M18 1c.6 3.4 1.6 4.4 5 5-3.4.6-4.4 1.6-5 5-.6-3.4-1.6-4.4-5-5 3.4-.6 4.4-1.6 5-5Z" fill="currentColor" stroke="none"/>
            <path d="M7 11h.1m4.6 0h.1m4.6 0h.1" stroke-width="2.75"/>
          </svg>
          <span>问问觅城</span>
        </button>
        <dialog ref="panel" class="cl-guide-panel" :class="{ 'cl-guide-wide': shops || checking || (search && busy) }" aria-labelledby="cl-guide-title"
          @close="close" @click.self="$refs.panel.close()">
          <div class="cl-guide-sheet">
            <header>
              <img src="/assets/favicon.svg" alt="" width="29" height="29">
              <h2 id="cl-guide-title">觅城助手</h2>
              <button v-if="logged && !checkout && !notePage" ref="permissions" class="cl-guide-settings" aria-label="授权设置"
                aria-controls="cl-guide-permissions" :aria-expanded="String(settings)"
                @click="permissions">
                <svg width="17" height="17" viewBox="0 0 20 20" fill="none" stroke="currentColor"
                  stroke-width="1.5" stroke-linejoin="round" aria-hidden="true">
                  <path d="M10 2 3 5v4q0 6 7 9 7-3 7-9V5Z"/><path d="m7 10 2 2 4-4"/>
                </svg>{{ grants.location || grants.profile ? '已授权' : '授权' }}
              </button>
              <button ref="close" class="cl-guide-x" aria-label="关闭助手" @click="$refs.panel.close()">
                <svg width="20" height="20" viewBox="0 0 20 20" stroke="currentColor" fill="none" aria-hidden="true">
                  <path d="M4 4l12 12M4 16 16 4" stroke-width="1.9" stroke-linecap="round"/>
                </svg>
              </button>
            </header>
            <section v-if="logged" v-show="settings" id="cl-guide-permissions">
              <p>定位和个性化授权仅用于本次对话。允许定位后，附近找店和门店对比会将本次位置发给本站。允许个性化后可参考你的兴趣推荐。</p>
              <button v-for="(name, scope) in {profile:'个性化', location:'定位'}"
                :key="scope" :disabled="locked && !grants[scope]" @click="toggle(scope)">
                {{ grants[scope] ? '撤销' : '允许' }}{{ name }}
              </button>
              <button v-if="noteAccess" :disabled="locked" @click="manageNotes">笔记授权</button>
            </section>
            <div v-if="notePage" ref="notes" tabindex="-1" class="cl-guide-body">
              <guide-notes :page="notePage" @back="noteBack" @list="noteList" @change="noteChange"></guide-notes>
            </div>
            <div v-if="checkout" ref="checkout" tabindex="-1" class="cl-guide-body" :data-state="checkout.state">
              <guide-checkout :card="checkout" @confirm="confirmVoucher" @lookup="lookupVoucher"
                @back="dismissVoucher"></guide-checkout>
            </div>
            <div v-show="!checkout && !notePage" class="cl-guide-body" ref="body" :data-state="view">
              <template v-if="view === 'welcome'">
                <div class="cl-guide-scene">
                  <p>杭州 · 探店指南</p>
                  <h3>今天想逛哪里？</h3>
                </div>
                <p v-if="reply" class="cl-guide-muted" role="status">{{ reply }}</p>
                <template v-if="logged">
                  <p class="cl-guide-intro">说说预算、时间和想去的地方，还能查券、对比花费。</p>
                  <button class="cl-guide-suggestion" @click="food">
                    美食 · 4.5 分起 · 人均 100 元内
                    <i class="el-icon-arrow-right" aria-hidden="true"></i>
                  </button>
                  <button class="cl-guide-suggestion" @click="dinner">
                    今晚九点还能吃饭，最好安静
                    <i class="el-icon-arrow-right" aria-hidden="true"></i>
                  </button>
                  <button class="cl-guide-suggestion" @click="suggest">
                    看看有哪些店铺分类
                    <svg width="17" height="17" viewBox="0 0 20 20" stroke="currentColor" fill="none"
                      stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                      <path d="M3 10h14m-6-6 6 6-6 6"/>
                    </svg>
                  </button>
                  <div class="cl-guide-pages">
                    <button v-if="grants.location" @click="nearby">找附近 500 米美食</button>
                    <button v-else @click="settings = true">定位找店</button>
                    <button @click="personalized">按我的偏好推荐</button>
                    <button v-if="search" @click="request('重新查询')">重新查询</button>
                  </div>
                </template>
                <div v-else class="cl-guide-login">
                  <p>登录后可以向助手提问，或者直接去逛店。</p>
                  <a class="cl-guide-signin" href="/login.html?return=%2F">登录觅城</a>
                  <a href="/shop-list.html">先逛逛店铺</a>
                </div>
              </template>
              <section v-else-if="choosing" class="cl-guide-orders" data-private>
                <h3>选择一笔订单</h3>
                <p class="cl-guide-muted">仅显示最近一页。订单由本站核对，不发给模型。</p>
                <p v-if="busy" role="status">正在读取订单…</p>
                <p v-else-if="!orders.length">还没有可选择的订单</p>
                <button v-for="order in orders" :key="order.id"
                  @click="action({type:'select_order', orderId:order.id})">
                    <b>{{ order.title }}</b><span>订单号 {{ order.id }}</span>
                </button>
                <a href="/orders.html">查看全部订单</a>
              </section>
              <template v-else>
                <p class="cl-guide-question" v-if="question">{{ question }}</p>
                <div aria-live="polite" aria-atomic="true" class="cl-guide-answer" :data-private="checking || selectedOrder ? '' : null">
                  <div v-if="view === 'processing'">
                    <span class="cl-guide-pulse" aria-hidden="true"></span>
                    <span v-if="progress" class="cl-guide-progress">{{ progress }}</span>
                    <span v-else>{{ reply || (busy ? '正在处理…' : '本轮结果尚未确认') }}</span>
                  </div>
                  <template v-else>
                    <div class="cl-guide-stamp">
                      <span>{{ label }}</span>
                      <span v-if="checked && (cards.length || shops)">更新于 {{ checked }}</span>
                    </div>
                    <p>{{ reply }}</p>
                  </template>
                </div>
                <p v-if="locateFailed" role="status" class="cl-guide-muted">未获取到当前位置。请检查浏览器定位权限，或告诉我想去的商圈。</p>
                <guide-shops v-if="shops" :result="shops" @ask="request" @action="action"
                  @source="source" @compare="compare" @checkout="reviewVoucher"></guide-shops>
                <section v-if="!locked && listVersion && shops && shops.alternatives.length"
                  class="cl-guide-adjust" aria-labelledby="cl-guide-adjust-title">
                  <h3 id="cl-guide-adjust-title">只改一项，重新找店</h3>
                  <button v-for="choice in shops.alternatives" :key="choice.field"
                    class="cl-guide-suggestion" @click="adjust(choice)">
                    {{ choice.label }}<i class="el-icon-arrow-right" aria-hidden="true"></i>
                  </button>
                  <button class="cl-guide-keep" @click="dismissAlternatives">暂不调整</button>
                </section>
                <guide-diagnosis v-if="checking" :result="diagnosis" @action="action"></guide-diagnosis>
                <div class="cl-guide-pages" v-if="!locked && (!shops || !shops.rows.length)">
                  <button v-if="selectedOrder" @click="request('刚才扣款了吗')">核对这笔订单的付款</button>
                  <button @click="suggest">查询分类</button>
                  <button v-if="search && needsPoint && !grants.location" @click="settings = true">设置定位授权</button>
                  <button v-if="search" @click="request('重新查询')">重新查询</button>
                  <button v-else-if="grants.location" @click="nearby">找附近 500 米美食</button>
                  <button v-if="grants.profile" @click="personalized">按我的偏好推荐</button>
                </div>
                <div class="cl-guide-cards" v-if="cards.length" aria-label="店铺分类">
                  <a v-for="card in cards" :key="card.id" :href="'/shop-list.html?type=' + card.id">
                    <span>{{ card.name }}</span>
                    <svg width="14" height="14" viewBox="0 0 16 16" stroke="currentColor" fill="none"
                      stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                      <path d="M4 12 12 4m-7 0h7v7"/>
                    </svg>
                  </a>
                </div>
                <button v-if="canCheck && !busy" class="cl-guide-refresh" @click="check">查看进度</button>
                <div v-if="!busy" class="cl-guide-links">
                  <a href="/shop-list.html">浏览全部店铺</a>
                  <a href="/orders.html">我的订单</a>
                </div>
              </template>
            </div>
            <footer v-if="logged && !checkout && !notePage">
              <button v-if="hasReceipt" type="button" class="cl-guide-refresh" :disabled="busy"
                @click="lookupVoucher">普通券结果待核实 · 查询本次结果</button>
              <div class="cl-guide-toolbar">
                <button :disabled="locked" @click="action({type:'recent_orders'})">查抢券进度</button>
                <button :disabled="locked || choosing" @click="ordersForMe">选择我的订单</button>
                <button v-if="canClear" class="cl-guide-clear" @click="action({type:'clear'})">清空对话</button>
              </div>
              <form @submit.prevent="ask">
                <textarea ref="draft" rows="2" v-model="draft" :disabled="locked" maxlength="1000" aria-label="向觅城助手提问"
                  :placeholder="checking || selectedOrder ? '例如，刚才扣款了吗？' : shops ? '继续调整预算，或问第二家有券吗' : '想看看哪类店铺？'" autocomplete="off" spellcheck="false"
                  @keydown="submitKey"></textarea>
                <button type="submit" :disabled="!mayAsk" aria-label="发送问题">
                  <svg width="19" height="19" viewBox="0 0 20 20" fill="none" stroke="currentColor"
                    stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <path d="M10 17V3m-6 6 6-6 6 6"/>
                  </svg>
                </button>
              </form>
              <p>请勿输入手机号、订单号或支付信息</p>
            </footer>
          </div>
        </dialog>
      </div>`,
  });
  // 离开页面、切换标签页或从历史快照还原时，原问题和本人记录均不再展示。
  window.addEventListener("pagehide", cancelOnLeave);
  document.addEventListener("visibilitychange", () => { if (document.hidden) cancelOnLeave(); });
}

async function enableGuide() {
  if (!["/", "/index.html"].includes(location.pathname) || !window.Vue || !window.HTMLDialogElement) return;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 2500);
  try {
    const response = await fetch("/assets/agent/config.json", {
      cache: "no-store", credentials: "omit", signal: controller.signal, redirect: "error",
    });
    if (!response.ok) return;
    const config = await response.json();
    if (config?.enabled !== true) return;
    const style = document.createElement("link");
    style.rel = "stylesheet";
    style.href = "/assets/agent/guide.css";
    style.onload = () => mount(config.progress === true);
    document.head.append(style);
  } catch {
    // 可选配置缺失、离线或格式错误时，继续使用原站。
  } finally {
    clearTimeout(timer);
  }
}

enableGuide();
