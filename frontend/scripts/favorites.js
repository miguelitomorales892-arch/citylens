import { images } from "./api.js";

// 同屏相同类型的卡片合并查状态。每个会话使用独立条目，离开页面时废弃未完成请求。
export function createFavorites(api, set) {
  const state = { owner: null, entries: {} };
  const queue = { shop: new Set(), blog: new Set() };
  let controller = new AbortController();
  const key = (type, id) => type + ":" + id;

  function reset(owner = null) {
    controller.abort();
    controller = new AbortController();
    queue.shop.clear();
    queue.blog.clear();
    state.entries = {};
    state.owner = owner;
  }

  function remember(type, id, saved) {
    const row = { saved, busy: saved == null, failed: false };
    set(state.entries, key(type, id), row);
    return row;
  }

  async function status(type, ids, signal) {
    try {
      const { data } = await api("/favorite/status", { params: { type, ids: ids.join(",") }, signal, quiet: true });
      if (signal.aborted) return;
      if (!Array.isArray(data)) throw new Error();
      const saved = new Set(data.map(String));
      for (const id of ids) {
        const row = state.entries[key(type, id)];
        if (row.saved === null) Object.assign(row, { saved: saved.has(id), busy: false });
      }
    } catch {
      if (signal.aborted) return;
      for (const id of ids) {
        const row = state.entries[key(type, id)];
        if (row.saved === null) Object.assign(row, { failed: true, busy: false });
      }
    }
  }

  function check(type, id) {
    if (!state.owner || !id) return;
    const old = state.entries[key(type, id)];
    if (old && !old.failed) return;
    remember(type, id, null);
    const pending = queue[type];
    pending.add(String(id));
    if (pending.size !== 1) return;
    const { signal } = controller;
    queueMicrotask(() => {
      if (signal.aborted) return;
      const ids = [...pending];
      pending.clear();
      for (let i = 0; i < ids.length; i += 100) status(type, ids.slice(i, i + 100), signal);
    });
  }

  async function toggle(type, id) {
    const row = state.entries[key(type, id)];
    if (!state.owner || row?.busy) return;
    if (!row || row.failed) return check(type, id);
    const { signal } = controller;
    row.busy = true;
    try {
      const { data } = await api("/favorite/" + type + "/" + id, {
        method: "PUT", params: { saved: !row.saved }, signal,
      });
      if (signal.aborted) return;
      if (typeof data !== "boolean") throw new Error("无法确认收藏状态");
      row.saved = data;
      return data;
    } catch (error) {
      if (signal.aborted) return;
      // 请求超时后服务端可能已完成写入，下次点击先重查，避免反向操作。
      row.failed = true;
      throw error;
    } finally {
      row.busy = false;
    }
  }
  return { state, reset, check, toggle, remember, key };
}

export const SaveButton = {
  props: { type: String, targetId: [String, Number], label: Boolean, detailPath: String },
  computed: {
    store() { return this.$root.favorites; },
    target() {
      const owner = this.store.state.owner;
      return owner && this.targetId ? owner + ":" + this.store.key(this.type, this.targetId) : "";
    },
    row() { return this.store.state.entries[this.store.key(this.type, this.targetId)]; },
    subject() { return this.type === "shop" ? "店铺" : "笔记"; },
    title() {
      if (this.row?.failed) return "重新查询收藏状态";
      return (this.row?.saved ? "取消收藏" : "收藏") + this.subject;
    },
  },
  watch: {
    target: { immediate: true, handler(value) { if (value) this.store.check(this.type, this.targetId); } },
  },
  methods: {
    async change() {
      const { type, targetId } = this;
      const detail = this.detailPath || (this.label ? location.pathname + location.search : "/" + type + "-detail.html?id=" + targetId);
      if (!this.$root.requireUser(detail + "#save-focus")) return;
      try {
        const saved = await this.store.toggle(type, targetId);
        if (saved == null || this._isDestroyed) return;
        this.$root.notify(saved ? "已加入我的收藏" : "已取消收藏");
        this.$emit("change", saved);
      } catch (error) {
        this.$root.showError(error);
      }
    },
  },
  template: `
    <button type="button" class="save-button" :class="{'with-label':label, saved:row && row.saved}"
      :title="title" :aria-label="title" :disabled="!$root.userReady || (row && row.busy)"
      :aria-pressed="row && row.saved != null && !row.failed ? String(row.saved) : null" @click.stop="change">
      <i v-if="row && row.failed" class="el-icon-refresh" aria-hidden="true"></i>
      <svg v-else viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linejoin="round" aria-hidden="true">
        <path d="M6 3h12a1 1 0 0 1 1 1v17l-7-4.7L5 21V4a1 1 0 0 1 1-1Z"/>
      </svg>
      <span v-if="label">{{ row && row.failed ? '重试' : row && row.saved ? '已收藏' : '收藏' + subject }}</span>
    </button>`,
};

export const FavoritesPage = {
  props: { api: Function },
  data() {
    const params = new URLSearchParams(location.search);
    return {
      type: params.get("kind") === "blog" ? "blog" : "shop",
      page: 1, size: 12, total: 0, rows: [], busy: false, error: "",
    };
  },
  mounted() { this.load(); },
  beforeDestroy() { this.request?.abort(); },
  methods: {
    images,
    choose(type) {
      if (type === this.type) return;
      this.type = type;
      this.rows = [];
      this.total = 0;
      history.replaceState(null, "", "/info.html?tab=favorites&kind=" + type);
      this.load(1);
    },
    async load(page = this.page) {
      this.request?.abort();
      const request = this.request = new AbortController();
      this.busy = true;
      this.error = "";
      const { type, size } = this;
      try {
        const result = await this.api("/favorite/list", { params: { type, page, size }, signal: request.signal });
        if (request.signal.aborted) return;
        if (!Array.isArray(result.data) || !Number.isSafeInteger(result.total)) throw new Error("收藏暂时无法读取");
        const last = Math.max(1, Math.ceil(result.total / size));
        if (page > last) return this.load(last);
        for (const row of result.data) this.$root.favorites.remember(type, row.id, true);
        this.rows = result.data;
        this.total = result.total;
        this.page = page;
      } catch (error) {
        if (!request.signal.aborted) this.error = error.message;
      } finally {
        if (!request.signal.aborted) this.busy = false;
      }
    },
    removed(id) {
      this.rows = this.rows.filter(row => String(row.id) !== String(id));
      this.total--;
      if (this.page * this.size <= this.total || (!this.rows.length && this.page > 1)) this.load();
    },
    async turn(page) {
      await this.load(page);
      this.$refs.heading?.focus();
    },
  },
  template: `
    <section class="saved-page">
      <a href="/info.html" class="saved-back"><i class="el-icon-arrow-left"></i>个人中心</a>
      <h1 ref="heading" tabindex="-1">我的收藏</h1>
      <div class="channels" role="group" aria-label="收藏类型">
        <button v-for="(name,key) in {shop:'店铺',blog:'笔记'}" :key="key"
          :aria-pressed="String(type===key)" @click="choose(key)">{{name}}</button>
        <span v-if="!busy && !error" class="saved-count" role="status">共 {{total}} {{ type==='shop' ? '家' : '篇' }}</span>
      </div>
      <div v-if="error" role="alert" class="inline-empty">{{error}} <button class="text-button" @click="load()">重试</button></div>
      <div v-else-if="busy" class="inline-empty" role="status">正在读取收藏…</div>
      <div v-else-if="!rows.length" class="empty-state">
        <i :class="type==='shop' ? 'el-icon-location-outline' : 'el-icon-notebook-2'" aria-hidden="true"></i>
        <h2>{{type==='shop' ? '还没有收藏店铺' : '还没有收藏笔记'}}</h2>
        <p>点一下照片上的书签，就能在这里找到它。</p>
        <a class="button primary" :href="type==='shop' ? '/shop-list.html' : '/'">{{type==='shop' ? '去找店' : '去看笔记'}}</a>
      </div>
      <div v-else class="blog-grid saved-grid">
        <article v-for="item in rows" :key="type+item.id" class="saved-entry">
          <a :href="'/'+type+'-detail.html?id='+item.id">
            <app-image :src="images(item.images)[0]" :shop-id="type==='shop' ? item.id : item.shopId" :card="true" alt=""></app-image>
            <h2>{{type==='shop' ? item.name : item.title}}</h2>
            <p v-if="type==='shop'">
              <span v-if="item.score!=null" class="saved-rating">★ {{ (item.score / 10).toFixed(1) }}</span>
              {{ item.area || item.address }} <span v-if="item.avgPrice!=null">· 人均 ¥{{item.avgPrice}}</span>
            </p>
            <p v-else>{{item.name || '探店作者'}} · {{ item.liked || 0 }} 人喜欢</p>
          </a>
          <save-button :type="type" :target-id="item.id" @change="!$event && removed(item.id)"></save-button>
        </article>
      </div>
      <div v-if="total>size" class="saved-pages">
        <button class="button soft" :disabled="busy || page<=1" @click="turn(page-1)">上一页</button>
        <span>{{page}} / {{Math.ceil(total/size)}}</span>
        <button class="button soft" :disabled="busy || page*size>=total" @click="turn(page+1)">下一页</button>
      </div>
    </section>`,
};
