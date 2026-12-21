import { ShopMap } from "./shop-map.js";
import { images } from "./api.js";
import { readLocation } from "./shop-recommendations.js";

const budgets = ["30", "50", "80", "100", "150"];
const scores = ["40", "45", "47", "49"];

// 门店类型以服务返回的名称为准，未预设图形的类型使用通用店铺图标。
const categoryIcons = {
  全部: "M5 3h3q2 0 2 2v3q0 2-2 2H5q-2 0-2-2V5q0-2 2-2Zm11 0h3q2 0 2 2v3q0 2-2 2h-3q-2 0-2-2V5q0-2 2-2ZM5 14h3q2 0 2 2v3q0 2-2 2H5q-2 0-2-2v-3q0-2 2-2Zm11 0h3q2 0 2 2v3q0 2-2 2h-3q-2 0-2-2v-3q0-2 2-2Z",
  美食: "M3 3v5a4 4 0 0 0 8 0V3M7 3v18m13 0V3c-4 1-5 6-5 10h5",
  音乐: "M8.5 18V5.5l12-3v13m-12-6 12-3M8.5 18a3.25 2.75 0 1 1-6.5 0 3.25 2.75 0 1 1 6.5 0Zm12-2.5a3.25 2.75 0 1 1-6.5 0 3.25 2.75 0 1 1 6.5 0Z",
  花艺: "M12 16c-5 0-7-3.5-7-10l4 3 3-6 3 6 4-3c0 6.5-2 10-7 10Zm0 0v5m0 0c-2-3-5-4-8-4 2 3 5 4 8 4Zm0 0c2-3 5-4 8-4-2 3-5 4-8 4Z",
  手作: "M8 8.5 20.5 21M8 15.5 20.5 3M9 6.5a3.25 3.25 0 1 1-6.5 0 3.25 3.25 0 1 1 6.5 0Zm0 11a3.25 3.25 0 1 1-6.5 0 3.25 3.25 0 1 1 6.5 0Z",
  咖啡: "M3 8h14v6a6 6 0 0 1-6 6H9a6 6 0 0 1-6-6V8Zm14 1h2a3 3 0 0 1 0 6h-2M7 5V2m6 3V2M2 21h17",
  烘焙: "M6 17a3 3 0 0 1-4-2C1 9 7 4 12 4s11 5 10 11a3 3 0 0 1-4 2l-4-3h-4l-4 3Zm1-11 3 8m7-8-3 8M3 10l5 5m13-5-5 5",
  亲子: "M17.5 6.5a8.5 8.5 0 1 1-11 0M10 4a2.8 2.8 0 1 1 4.3 3.2c-.8.7-2.3 1-3.3-.1M9 12v1m6-1v1m-5.5 3a4 4 0 0 0 5 0",
  茶饮: "M4 7.5h16m-14-.1L8 21h8l2-13.6M5.5 7C7.3 2 16.7 2 18.5 7m-4-3 3-2m-7.5 12h.1m4-2h.1m-1.6 5h.1",
  书店: "M12 6C8 3 5 3 2 4v15c3.5-1 7-1 10 1.5 3-2.5 6.5-2.5 10-1.5V4c-3-1-6-1-10 2Zm0 0v14",
  运动: "M7 17a1.5 1.5 0 0 1-3 0V7a1.5 1.5 0 0 1 3 0Zm13 0a1.5 1.5 0 0 1-3 0V7a1.5 1.5 0 0 1 3 0ZM7 12h10M2 10v4m20-4v4",
};

function validId(value) {
  const id = String(value);
  return /^[1-9]\d{0,18}$/.test(id) && (id.length < 19 || id <= "9223372036854775807");
}

// 兼容首页的 ?type=…&name=… 和 ?keyword=…，分类名称由接口提供。
// 不从链接接受位置，不在刷新或返回时发起定位。
export function initialSearch(search) {
  const q = new URLSearchParams(search);
  const type = q.get("type") || q.get("typeId");
  const typeId = validId(type) ? type : "";
  return {
    typeId,
    keyword: (q.get("keyword") || "").trim().slice(0, 50),
    sort: q.get("sort") === "price" ? "price" : "score",
    area: typeId && (q.get("area") || "").trim().slice(0, 128),
    maxPrice: typeId && budgets.includes(q.get("maxPrice")) ? q.get("maxPrice") : "",
    minScore: typeId && scores.includes(q.get("minScore")) ? q.get("minScore") : "",
    hasVoucher: !!typeId && q.get("hasVoucher") === "true",
  };
}

// 只恢复地图视图、已加载的页数和选中门店。刷新时不重放定位，也不允许任意长的请求链。
export function initialMap(search) {
  const q = new URLSearchParams(search);
  const map = q.get("view") === "map";
  const pages = map && /^[2-5]$/.test(q.get("pages")) ? Number(q.get("pages")) : 1;
  const focus = map && validId(q.get("focus")) ? q.get("focus") : "";
  return { map, pages, focus };
}

function searchQuery(filters, { map, pages, focus }) {
  const q = new URLSearchParams();
  if (filters.typeId) q.set("type", filters.typeId);
  if (filters.sort === "price") q.set("sort", filters.sort);
  for (const key of ["keyword", "area", "maxPrice", "minScore", "hasVoucher"]) {
    if (filters[key]) q.set(key, filters[key]);
  }
  if (map) {
    q.set("view", "map");
    if (pages > 1) q.set("pages", Math.min(pages, 5));
    if (focus) q.set("focus", focus);
  }
  return q.toString();
}

function searchUrl(filters, view) {
  const query = searchQuery(filters, view);
  return "/shop-list.html" + (query ? "?" + query : "");
}

// from 仅承载一层已编码的筛选参数。始终重建站内路径，不把来源当作跳转地址。
export function catalogReturn(from) {
  if (typeof from !== "string" || !from || /[/?#]/.test(from)) return "";
  const url = searchUrl(initialSearch(from), initialMap(from));
  return url.includes("?") ? url : "";
}

export const ShopExplorer = {
  components: { ShopMap },
  props: {
    api: { type: Function, required: true },
    types: { type: Array, default: () => [] },
    typesError: Boolean,
  },
  data() {
    const filters = initialSearch(globalThis.location?.search);
    return {
      filters, draft: filters.keyword, budgets, scores,
      view: initialMap(globalThis.location?.search),
      areas: [], areasFailed: false, mobileFilters: false,
      scrollLeft: false, scrollRight: false,
      rows: [], page: 1, total: 0, busy: true, error: "",
      point: null, locating: false, locationNotice: "",
    };
  },
  computed: {
    categories() {
      return [{ id: "", name: "全部" }, ...this.types];
    },
    filterCount() {
      const { area, maxPrice, minScore, hasVoucher } = this.filters;
      return [area, maxPrice, minScore, hasVoucher].filter(Boolean).length;
    },
    more() {
      return this.rows.length > 0 && this.rows.length < this.total;
    },
    areaList() {
      const current = this.filters.area;
      return current && !this.areas.includes(current) ? [current, ...this.areas] : this.areas;
    },
  },
  watch: {
    types() { this.$nextTick(this.showCategory); },
    "filters.typeId"() { this.$nextTick(this.showCategory); },
  },
  mounted() {
    this.showCategory();
    if (globalThis.ResizeObserver) {
      this.trackSize = new ResizeObserver(this.showCategory);
      this.trackSize.observe(this.$refs.track);
    }
    this.loadAreas();
    this.load(false, this.view.pages);
  },
  beforeDestroy() {
    this.pending?.abort();
    this.areaRequest?.abort();
    this.trackSize?.disconnect();
    this.locating = false;
    this.locationJob = null;
  },
  methods: {
    images,
    syncUrl() {
      const url = searchUrl(this.filters, this.view);
      globalThis.history?.replaceState(globalThis.history.state, "", url);
      this.$emit("url-change", url);
    },
    setMap(map) {
      if (this.view.map === map) return;
      this.view.map = map;
      this.syncUrl();
      if (map) this.$nextTick(() => {
        // 只响应手动切换。自动恢复及地图内选店不改变外层页面的滚动位置。
        const panel = this.$refs.mapView?.$el;
        if (!panel || panel.clientWidth > 820) return;
        const reduced = globalThis.matchMedia?.("(prefers-reduced-motion: reduce)").matches;
        panel.scrollIntoView({ block: "nearest", behavior: reduced ? "instant" : "smooth" });
      });
    },
    selectMapShop(id) {
      this.view.focus = String(id);
      this.syncUrl();
    },
    detailUrl(id) {
      const from = searchQuery(this.filters, { ...this.view, focus: id });
      return "/shop-detail.html?id=" + id + (from ? "&from=" + encodeURIComponent(from) : "");
    },
    icon(name) {
      return categoryIcons[name] || "M4 10v11h16V10M2 10l3-7h14l3 7H2Zm7 11v-7h6v7";
    },
    updateArrows() {
      const track = this.$refs.track;
      if (!track) return;
      this.scrollLeft = track.scrollLeft > 1;
      this.scrollRight = track.scrollLeft + track.clientWidth < track.scrollWidth - 1;
    },
    showCategory() {
      // 从搜索链接进入时仅移动分类栏，页面垂直位置不变。
      const track = this.$refs.track;
      if (!track) return;
      const active = track.querySelector('[aria-pressed="true"]');
      if (active) track.scrollLeft = active.offsetLeft - (track.clientWidth - active.clientWidth) / 2;
      this.updateArrows();
    },
    pageCategories(direction) {
      const track = this.$refs.track;
      track.scrollBy({ left: direction * track.clientWidth });
    },
    typeName(id) {
      return this.types.find(type => String(type.id) === String(id))?.name || "";
    },
    distance(meters) {
      if (!Number.isFinite(meters) || meters < 0) return "";
      return meters < 1000 ? Math.round(meters) + " 米" : (meters / 1000).toFixed(1) + " 公里";
    },
    async loadAreas() {
      this.areaRequest?.abort();
      const request = this.areaRequest = new AbortController();
      this.areasFailed = false;
      try {
        const { data } = await this.api("/shop/areas", { signal: request.signal });
        if (request.signal.aborted) return;
        if (!Array.isArray(data)) throw new Error();
        this.areas = data;
      } catch {
        if (!request.signal.aborted) this.areasFailed = true;
      }
    },
    search() {
      this.filters.keyword = this.draft.trim().slice(0, 50);
      return this.load();
    },
    chooseType(id) {
      this.filters.typeId = String(id);
      if (!id) {
        this.mobileFilters = false;
        // /shop/catalog 支持跨分类的名称检索和排序，不能静默忽略高级条件。
        const { keyword, sort } = this.filters;
        this.filters = { ...initialSearch(""), keyword, sort: sort === "price" ? sort : "score" };
        this.point = null;
      }
      return this.load();
    },
    reset() {
      this.mobileFilters = false;
      this.filters = initialSearch("");
      this.point = null;
      this.draft = "";
      return this.load();
    },
    locate() {
      return readLocation(globalThis.navigator?.geolocation);
    },
    async sortBy(sort) {
      if (sort === "distance") {
        if (!this.filters.typeId || this.locating) return;
        this.locating = true;
        this.locationNotice = "";
        const request = this.locationJob = this.locate();
        const point = await request;
        // 切换筛选或退出页面时，放弃尚未返回的定位结果。
        if (!this.locating || this.locationJob !== request) return;
        this.locationJob = null;
        this.locating = false;
        if (!point) {
          this.locationNotice = "未能获取当前位置，请检查浏览器权限或改用其他排序。";
          return;
        }
        this.point = point;
      } else {
        this.point = null;
      }
      this.filters.sort = sort;
      return this.load();
    },
    async load(append = false, restorePages = 0) {
      if (append && (this.busy || !this.more)) return;
      this.pending?.abort();
      const request = this.pending = new AbortController();
      this.error = "";
      this.busy = true;
      if (!append) {
        this.locating = false;
        this.locationJob = null;
        this.locationNotice = "";
        this.rows = [];
        this.total = 0;
        this.page = 1;
        if (!restorePages) {
          this.view.focus = "";
          this.view.pages = 1;
        }
        this.syncUrl();
      }
      const { keyword, sort, typeId, area, minScore, maxPrice, hasVoucher } = this.filters;
      const params = { keyword, sort, page: this.page, size: 12 };
      const options = { params, signal: request.signal };
      try {
        // 按分类组合查询交给服务端做过滤、排序、计数和分页。
        if (typeId) {
          Object.assign(params, { typeId, area, minScore, maxPrice });
          if (hasVoucher) params.hasVoucher = true;
          if (sort === "distance") Object.assign(params, this.point);
        }
        do {
          params.page = this.page;
          const result = await this.api(typeId ? "/shop/search" : "/shop/catalog", options);
          if (request.signal.aborted) return;
          if (!Array.isArray(result.data) || !Number.isSafeInteger(result.total)
              || result.data.some(shop => !validId(shop?.id))) {
            throw new Error("店铺列表暂时不可用");
          }
          this.rows = this.rows.concat(result.data);
          this.total = result.data.length ? result.total : this.rows.length;
          this.view.pages = this.page;
          this.page++;
        } while (this.view.map && this.more && this.page <= restorePages);
        if (this.view.map) this.syncUrl();
      } catch (error) {
        if (!request.signal.aborted) this.error = error.message || "暂时无法读取店铺";
      } finally {
        if (!request.signal.aborted) this.busy = false;
      }
    },
  },
  template: `
    <section class="shop-explorer" aria-labelledby="guide-title">
      <header class="guide-title">
        <div class="guide-heading">
          <h1 id="guide-title">发现好店</h1>
          <span class="guide-count" role="status" aria-live="polite">
            <template v-if="!busy && !error">共 {{ total }} 家</template>
          </span>
        </div>
        <form role="search" @submit.prevent="search">
          <i class="el-icon-search" aria-hidden="true"></i>
          <input v-model="draft" type="search" maxlength="50" placeholder="搜索店名，比如咖啡、火锅" aria-label="搜索店名">
          <button type="submit">搜索</button>
        </form>
        <div class="guide-view" role="group" aria-label="找店视图">
          <button type="button" :aria-pressed="String(!view.map)" @click="setMap(false)">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M8 5h13M8 12h13M8 19h13M3 5h.5M3 12h.5M3 19h.5"/></svg>列表
          </button>
          <button type="button" :aria-pressed="String(view.map)" @click="setMap(true)">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M2 6l7-3 6 3 7-3v15l-7 3-6-3-7 3ZM9 3v15m6-12v15"/></svg>地图
          </button>
        </div>
      </header>

      <div class="guide-index">
        <div class="guide-types" role="group" aria-label="店铺分类" ref="track" @scroll.passive="updateArrows">
          <button v-for="type in categories" :key="type.id" type="button"
            :aria-pressed="String(filters.typeId === String(type.id))" @click="chooseType(type.id)">
            <svg aria-hidden="true" viewBox="0 0 24 24"><path :d="icon(type.name)" /></svg>
            {{ type.name }}
          </button>
        </div>
        <button v-if="scrollLeft || scrollRight" class="guide-prev" :disabled="!scrollLeft" type="button" aria-label="向左浏览分类" @click="pageCategories(-1)">
          <i class="el-icon-arrow-left" aria-hidden="true"></i>
        </button>
        <button v-if="scrollLeft || scrollRight" class="guide-next" :disabled="!scrollRight" type="button" aria-label="向右浏览分类" @click="pageCategories(1)">
          <i class="el-icon-arrow-right" aria-hidden="true"></i>
        </button>
      </div>
      <button v-if="typesError" class="guide-link" type="button" @click="$emit('reload-types')">重新加载分类</button>
      <div class="guide-toolbar">
        <div class="guide-sort" role="group" aria-label="店铺排序">
          <button type="button" :aria-pressed="String(filters.sort === 'score')" @click="sortBy('score')">评分优先</button>
          <button type="button" :aria-pressed="String(filters.sort === 'price')" @click="sortBy('price')">价格最低</button>
          <button type="button" :disabled="!filters.typeId || locating" :aria-pressed="String(filters.sort === 'distance')"
            :title="filters.typeId ? '仅查询附近 5 公里' : '请先选择分类'" @click="sortBy('distance')">
            <i class="el-icon-aim" aria-hidden="true"></i>{{ locating ? "定位中" : "离我最近" }}
          </button>
        </div>
        <button class="guide-mobile-toggle" type="button" aria-controls="guide-controls"
          :aria-expanded="String(mobileFilters)" @click="mobileFilters = !mobileFilters">
          <i class="el-icon-s-operation" aria-hidden="true"></i>{{ mobileFilters ? "收起" : "筛选" }}
          <span v-if="filterCount">{{ filterCount }}</span>
        </button>
        <div id="guide-controls" :class="{expanded: mobileFilters}">
          <p v-if="!filters.typeId" class="guide-hint">
            <i class="el-icon-s-operation" aria-hidden="true"></i>选择分类后，可按商圈、预算、评分和距离筛选
            <button v-if="filters.keyword || filters.sort !== 'score'" type="button" class="guide-link" @click="reset">重置</button>
          </p>
          <fieldset v-else class="guide-fields" aria-label="筛选店铺">
            <label :class="{chosen: filters.area}">
              <select v-model="filters.area" aria-label="商圈" @change="load()">
                <option value="">全部商圈</option>
                <option v-for="area in areaList" :value="area" :key="area">{{ area }}</option>
              </select>
            </label>
            <label :class="{chosen: filters.maxPrice}">
              <select v-model="filters.maxPrice" aria-label="人均预算" @change="load()">
                <option value="">人均预算</option>
                <option v-for="value in budgets" :value="value" :key="value">{{ value }} 元以内</option>
              </select>
            </label>
            <label :class="{chosen: filters.minScore}">
              <select v-model="filters.minScore" aria-label="最低评分" @change="load()">
                <option value="">最低评分</option>
                <option v-for="value in scores" :value="value" :key="value">{{ (value / 10).toFixed(1) }} 分及以上</option>
              </select>
            </label>
            <label class="guide-vouchers">
              <input v-model="filters.hasVoucher" type="checkbox" @change="load()">只看有券
            </label>
            <button type="button" class="guide-link" @click="reset">重置</button>
            <button class="guide-mobile-apply" type="button" @click="mobileFilters = false">查看结果</button>
          </fieldset>
        </div>
      </div>
      <button v-if="areasFailed && filters.typeId" class="guide-link" type="button" @click="loadAreas">重新加载商圈</button>
      <div class="guide-current" v-if="filters.keyword || point || filterCount">
        <button v-if="filters.keyword" type="button" @click="draft = ''; search()">“{{ filters.keyword }}” <i class="el-icon-close" aria-label="移除关键词"></i></button>
        <button v-if="point" type="button" @click="sortBy('score')">附近 5 公里 <i class="el-icon-close" aria-label="停用位置"></i></button>
        <button v-if="filters.area" class="guide-applied" type="button" @click="filters.area = ''; load()">{{ filters.area }} <i class="el-icon-close" aria-label="不限商圈"></i></button>
        <button v-if="filters.maxPrice" class="guide-applied" type="button" @click="filters.maxPrice = ''; load()">人均不超过 {{ filters.maxPrice }} 元 <i class="el-icon-close" aria-label="不限预算"></i></button>
        <button v-if="filters.minScore" class="guide-applied" type="button" @click="filters.minScore = ''; load()">{{ (filters.minScore / 10).toFixed(1) }} 分及以上 <i class="el-icon-close" aria-label="不限评分"></i></button>
        <button v-if="filters.hasVoucher" class="guide-applied" type="button" @click="filters.hasVoucher = false; load()">有优惠券 <i class="el-icon-close" aria-label="不限优惠券"></i></button>
      </div>
      <p v-if="locationNotice" class="guide-hint" role="status">{{ locationNotice }}</p>

      <shop-map v-if="view.map && rows.length" ref="mapView" :rows="rows" :total="total" :point="point"
        :selected="view.focus" :detail-url="detailUrl" :distance="distance" @select="selectMapShop"></shop-map>
      <div v-else class="guide-grid" :class="{'guide-single': rows.length === 1 && !more}" :aria-busy="String(busy)">
        <article v-for="(shop,index) in rows" :key="shop.id" class="guide-entry">
          <a class="guide-shop" :href="detailUrl(shop.id)">
            <div class="guide-photo">
              <app-image :src="images(shop.images)[0]" :shop-id="shop.id" :card="rows.length > 1" :eager="index < 4" alt=""></app-image>
              <div v-if="shop.openHours || (point && distance(shop.distance))" class="guide-window">
                <span v-if="shop.openHours"><i class="el-icon-time" aria-hidden="true"></i>{{ shop.openHours }}</span>
                <span v-if="point && distance(shop.distance)"><i class="el-icon-aim" aria-hidden="true"></i>{{ distance(shop.distance) }}</span>
              </div>
            </div>
            <div class="guide-info">
              <h2 :title="shop.name">{{ shop.name }}</h2>
              <strong v-if="shop.score != null" class="guide-rating">
                <i class="el-icon-star-on" aria-hidden="true"></i>{{ (shop.score / 10).toFixed(1) }}
              </strong>
              <span v-else class="guide-no-score">暂无评分</span>
            </div>
            <p class="guide-review">
              <span v-if="typeName(shop.typeId)">{{ typeName(shop.typeId) }}</span>
              <span v-if="shop.comments != null">{{ shop.comments }} 条评价</span>
              <span v-if="shop.avgPrice != null">人均 ¥{{ shop.avgPrice }}</span>
            </p>
            <p v-if="shop.area || shop.address" class="guide-address" :title="shop.address">
              <i class="el-icon-location-outline" aria-hidden="true"></i>{{ shop.area }} {{ shop.address }}
            </p>
            <span v-if="rows.length === 1 && !more" class="guide-open">查看店铺 <i class="el-icon-top-right" aria-hidden="true"></i></span>
          </a>
          <save-button type="shop" :target-id="shop.id" :detail-path="detailUrl(shop.id)"></save-button>
        </article>
      </div>
      <p v-if="busy" class="guide-message" role="status"><i class="el-icon-loading" aria-hidden="true"></i> 正在查找店铺…</p>
      <p v-else-if="error" class="guide-message" role="alert">{{ error }} <button type="button" class="guide-link" @click="load(rows.length > 0)">重试</button></p>
      <div v-else-if="!rows.length" class="guide-message">
        <i class="el-icon-search" aria-hidden="true"></i>
        <h2>{{ point ? "附近 5 公里内暂无符合条件的店铺" : "没有匹配的店铺" }}</h2>
        <button v-if="point" type="button" class="guide-link" @click="sortBy('score')">不限距离，继续查找</button>
        <button v-else type="button" class="guide-link" @click="reset">清除筛选，查看全部好店</button>
      </div>
      <button v-else-if="more" class="guide-more" type="button" @click="load(true)">加载更多好店 <i class="el-icon-arrow-down" aria-hidden="true"></i></button>
    </section>`,
};
