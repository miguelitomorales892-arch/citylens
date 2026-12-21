import { images } from "./api.js";
import { readLocation } from "./shop-recommendations.js";

const budgets = ["30", "50", "80", "100", "150"];
const scores = ["40", "45", "47", "49"];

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

function searchUrl(filters) {
  const q = new URLSearchParams();
  if (filters.typeId) q.set("type", filters.typeId);
  if (filters.sort === "price") q.set("sort", filters.sort);
  for (const key of ["keyword", "area", "maxPrice", "minScore", "hasVoucher"]) {
    if (filters[key]) q.set(key, filters[key]);
  }
  return "/shop-list.html" + (q.size ? "?" + q : "");
}

export const ShopExplorer = {
  props: {
    api: { type: Function, required: true },
    types: { type: Array, default: () => [] },
    typesError: Boolean,
  },
  data() {
    const filters = initialSearch(globalThis.location?.search);
    return {
      filters, draft: filters.keyword, budgets, scores,
      areas: [], areasFailed: false, mobileFilters: false,
      rows: [], page: 1, total: 0, busy: true, error: "",
      point: null, locating: false, locationNotice: "",
    };
  },
  computed: {
    category() {
      return this.typeName(this.filters.typeId);
    },
    more() {
      return this.rows.length > 0 && this.rows.length < this.total;
    },
    areaList() {
      const current = this.filters.area;
      return current && !this.areas.includes(current) ? [current, ...this.areas] : this.areas;
    },
  },
  mounted() {
    this.loadAreas();
    this.load();
  },
  beforeDestroy() {
    this.pending?.abort();
    this.areaRequest?.abort();
    this.locating = false;
    this.locationJob = null;
  },
  methods: {
    images,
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
        // /shop/catalog 支持跨分类的名称检索和排序，不能静默忽略高级条件。
        const { keyword, sort } = this.filters;
        this.filters = { ...initialSearch(""), keyword, sort: sort === "price" ? sort : "score" };
        this.point = null;
      }
      return this.load();
    },
    reset() {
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
    async load(append = false) {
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
        const url = searchUrl(this.filters);
        globalThis.history?.replaceState(null, "", url);
        this.$emit("url-change", url);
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
        const result = typeId
          ? await this.api("/shop/search", options)
          : await this.api("/shop/catalog", options);
        if (request.signal.aborted) return;
        if (!Array.isArray(result.data) || !Number.isSafeInteger(result.total)
            || result.data.some(shop => !validId(shop?.id))) {
          throw new Error("店铺列表暂时不可用");
        }
        this.rows = this.rows.concat(result.data);
        this.total = result.data.length ? result.total : this.rows.length;
        this.page++;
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
        <h1 id="guide-title">发现好店<span>.</span></h1>
        <form role="search" @submit.prevent="search">
          <i class="el-icon-search" aria-hidden="true"></i>
          <input v-model="draft" type="search" maxlength="50" placeholder="搜店名，比如咖啡、火锅" aria-label="搜索店名">
          <button type="submit">搜索</button>
        </form>
      </header>
      <div class="guide-layout">
        <aside class="guide-sidebar" aria-label="筛选店铺">
          <div class="guide-toolbar">
            <h2>筛选条件</h2>
            <button class="guide-mobile-toggle" type="button" aria-controls="guide-controls"
              :aria-expanded="String(mobileFilters)" @click="mobileFilters = !mobileFilters">
              <i class="el-icon-s-operation" aria-hidden="true"></i>
              {{ mobileFilters ? "收起筛选" : (category || "全部分类") + " · 筛选" }}
              <i :class="mobileFilters ? 'el-icon-arrow-up' : 'el-icon-arrow-down'" aria-hidden="true"></i>
            </button>
            <button type="button" class="guide-link" @click="reset">重置</button>
          </div>
          <div id="guide-controls" :class="{ expanded: mobileFilters }">
            <h3>店铺分类</h3>
            <div class="guide-types">
              <button type="button" :aria-pressed="String(!filters.typeId)" @click="chooseType('')">全部</button>
              <button v-for="type in types" :key="type.id" type="button"
                :aria-pressed="String(filters.typeId === String(type.id))" @click="chooseType(type.id)">{{ type.name }}</button>
            </div>
            <button v-if="typesError" class="guide-link" type="button" @click="$emit('reload-types')">重新加载分类</button>
            <p v-if="!filters.typeId" class="guide-hint">选择一个分类后，可按商圈、预算、评分和距离找店。</p>
            <fieldset class="guide-fields" :disabled="!filters.typeId">
              <label>商圈
                <select v-model="filters.area" @change="load()">
                  <option value="">全部商圈</option>
                  <option v-for="area in areaList" :value="area" :key="area">{{ area }}</option>
                </select>
              </label>
              <button v-if="areasFailed" class="guide-link" type="button" @click="loadAreas">重新加载商圈</button>
              <label>人均预算
                <select v-model="filters.maxPrice" @change="load()">
                  <option value="">不限预算</option>
                  <option v-for="value in budgets" :value="value" :key="value">{{ value }} 元以内</option>
                </select>
              </label>
              <label>最低评分
                <select v-model="filters.minScore" @change="load()">
                  <option value="">不限评分</option>
                  <option v-for="value in scores" :value="value" :key="value">{{ (value / 10).toFixed(1) }} 分及以上</option>
                </select>
              </label>
              <label class="guide-vouchers"><input v-model="filters.hasVoucher" type="checkbox" @change="load()">只看有券的店铺</label>
            </fieldset>
            <button class="guide-mobile-apply" type="button" @click="mobileFilters = false">查看结果</button>
          </div>
        </aside>
        <div class="guide-results">
          <div class="guide-count" role="status">
            <div><strong>{{ category || '全部好店' }}</strong><span v-if="!busy && !error">共 {{ total }} 家</span></div>
            <div class="guide-sort" role="group" aria-label="店铺排序">
              <button type="button" :aria-pressed="String(filters.sort === 'score')" @click="sortBy('score')">评分优先</button>
              <button type="button" :aria-pressed="String(filters.sort === 'price')" @click="sortBy('price')">价格最低</button>
              <button type="button" :disabled="!filters.typeId || locating" :aria-pressed="String(filters.sort === 'distance')"
                @click="sortBy('distance')"><i class="el-icon-aim" aria-hidden="true"></i>
                {{ locating ? "定位中" : "离我最近" }}</button>
            </div>
          </div>
          <div v-if="filters.keyword || filters.area || filters.maxPrice || filters.minScore || filters.hasVoucher || point"
            class="guide-current">
            <button v-if="filters.keyword" type="button" @click="draft = ''; search()">“{{ filters.keyword }}” <i class="el-icon-close" aria-label="移除关键词"></i></button>
            <span v-if="filters.area">{{ filters.area }}</span>
            <span v-if="filters.maxPrice">人均不超过 {{ filters.maxPrice }} 元</span>
            <span v-if="filters.minScore">{{ (filters.minScore / 10).toFixed(1) }} 分及以上</span>
            <span v-if="filters.hasVoucher">有优惠券</span>
            <button v-if="point" type="button" @click="sortBy('score')">附近 5 公里 <i class="el-icon-close" aria-label="停用位置"></i></button>
          </div>
          <p v-if="locationNotice" class="guide-hint" role="status">{{ locationNotice }}</p>
          <div :aria-busy="String(busy)">
            <a class="guide-shop" v-for="shop in rows" :key="shop.id" :href="'/shop-detail.html?id=' + shop.id">
              <app-image :src="images(shop.images)[0]" alt=""></app-image>
              <div class="guide-info">
                <p class="guide-tag">{{ typeName(shop.typeId) }}<span v-if="shop.area">{{ shop.area }}</span></p>
                <h2>{{ shop.name }}</h2>
                <div class="guide-review">
                  <strong v-if="shop.score != null"><i class="el-icon-star-on" aria-hidden="true"></i>{{ (shop.score / 10).toFixed(1) }}</strong>
                  <span v-else>暂无评分</span>
                  <span v-if="shop.comments != null">{{ shop.comments }} 条评价</span>
                  <span v-if="shop.avgPrice != null">人均 ¥{{ shop.avgPrice }}</span>
                </div>
                <p class="guide-address"><span v-if="point && distance(shop.distance)">{{ distance(shop.distance) }} · </span>{{ shop.address }}</p>
              </div>
              <div class="guide-end">
                <i class="el-icon-top-right" aria-hidden="true"></i>
                <span v-if="shop.openHours">{{ shop.openHours }}</span>
              </div>
            </a>
          </div>
          <p v-if="busy" class="guide-message" role="status">正在查找店铺…</p>
          <p v-else-if="error" class="guide-message" role="alert">{{ error }} <button type="button" class="guide-link" @click="load(rows.length > 0)">重试</button></p>
          <div v-else-if="!rows.length" class="guide-message">
            <h2>{{ point ? "附近 5 公里内暂无符合条件的店铺" : "没有匹配的店铺" }}</h2>
            <button v-if="point" type="button" class="guide-link" @click="sortBy('score')">不限距离，继续查找</button>
            <button v-else type="button" class="guide-link" @click="reset">清除筛选，查看全部好店</button>
          </div>
          <button v-else-if="more" class="guide-more" type="button" @click="load(true)">加载更多好店 <i class="el-icon-arrow-down" aria-hidden="true"></i></button>
        </div>
      </div>
    </section>`,
};
