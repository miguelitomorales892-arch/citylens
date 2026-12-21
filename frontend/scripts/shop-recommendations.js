import { images } from "./api.js";

// 只在用户主动点击后调用一次浏览器定位。拒绝、超时、缺少权限或坐标不完整时，
// 返回空值并继续请求普通推荐。不能拿默认城市坐标冒充用户位置，也不能把 0 当成缺失。
export async function readLocation(geolocation) {
  try {
    const position = await new Promise((resolve, reject) => {
      geolocation.getCurrentPosition(resolve, reject, { timeout: 6000, maximumAge: 0 });
    });
    const { longitude: x, latitude: y } = position.coords;
    if (Number.isFinite(x) && Math.abs(x) <= 180 && Number.isFinite(y) && Math.abs(y) <= 90) {
      return { x, y };
    }
  } catch {
    // 浏览器可能拒绝授权，也可能在非安全来源下根本不提供此接口。
  }
  return null;
}

// 店铺编号可能由长整数转换成字符串。沿用原始十进制值，禁止把错误编号拼进详情地址。
function validShop(shop) {
  const id = shop?.id;
  if (typeof id !== "string" && !Number.isSafeInteger(id)) return false;
  const value = String(id);
  return /^[1-9]\d{0,18}$/.test(value) && (value.length < 19 || value <= "9223372036854775807");
}

export const ShopRecommendations = {
  props: { api: Function, typeName: Function },
  data() {
    return { rows: [], busy: false, nearby: false, notice: "", failed: false };
  },
  mounted() {
    // 游客和登录用户都能查看。首屏不读取定位权限，不在 URL 中传用户编号。
    this.load();
  },
  beforeDestroy() {
    // 切换到精选好店、离开首页或者更换账号时，浏览器的定位弹框可能尚未结束。
    // 既取消已经发出的请求，也阻止迟到的位置回调在组件销毁后继续发送坐标。
    this.pending?.abort();
  },
  methods: {
    images,
    locate() {
      return readLocation(globalThis.navigator?.geolocation);
    },
    distance(meters) {
      // 只有本次主动定位成功并且店铺实际有距离时才显示，空值不能显示成“0 米”。
      if (!this.nearby || !Number.isFinite(meters) || meters < 0) return "";
      return meters < 1000 ? Math.round(meters) + " 米" : (meters / 1000).toFixed(1) + " 公里";
    },
    async load(useLocation = false) {
      if (this.busy) return;
      const pending = new AbortController();
      this.pending = pending;
      this.busy = true;
      this.failed = false;
      this.nearby = false;
      this.rows = [];
      this.notice = useLocation ? "正在获取位置…" : "正在挑选店铺…";
      try {
        // 坐标仅存在于这次调用中，切回普通推荐、重试和重新进入页面都不复用。
        const point = useLocation === true ? await this.locate() : null;
        if (pending.signal.aborted) return;
        this.notice = "正在挑选店铺…";
        const { data } = await this.api("/shop/recommendations", {
          params: { limit: 6, ...point },
          quiet: true,
          signal: pending.signal,
        });
        if (pending.signal.aborted) return;
        // 后端已做不同品类的穿插，直接按响应顺序展示。按 rank_score 再排序会破坏这一步。
        this.rows = Array.isArray(data) ? data.filter(validShop) : [];
        this.nearby = !!point;
        this.notice = useLocation && !point ? "未获取到位置，已按普通方式推荐。" : "";
      } catch {
        if (pending.signal.aborted) return;
        // 不展示定位异常原文或请求 URL，保持推荐失败和确实没有候选店铺两种状态可区分。
        this.failed = true;
        this.notice = "推荐暂时不可用，请稍后重试。";
      } finally {
        if (!pending.signal.aborted) this.busy = false;
      }
    },
  },
  template: `
    <section aria-label="推荐店铺" :aria-busy="busy">
      <div class="recommend-actions">
        <button class="text-button" type="button" :disabled="busy" @click="load(!nearby)">
          <i class="el-icon-location-outline" aria-hidden="true"></i>
          {{ nearby ? "不使用位置" : "使用当前位置推荐" }}
        </button>
        <button v-if="failed || (!busy && !rows.length)" class="text-button"
          type="button" @click="load()">{{ failed ? "重试" : "刷新" }}</button>
      </div>
      <p class="recommend-note" role="status">{{ notice }}</p>
      <p v-if="!busy && !failed && !rows.length" class="recommend-note">
        暂无推荐店铺，<a class="text-button" href="/shop-list.html">去逛逛全部好店</a>
      </p>
      <a v-for="shop in rows" :key="shop.id" class="mini-shop"
        :href="'/shop-detail.html?id=' + shop.id">
        <app-image :src="images(shop.images)[0]" :shop-id="shop.id" alt=""></app-image>
        <div>
          <h3>{{ shop.name }}</h3>
          <div class="mini-rating">
            <rating-stars :score="shop.score"></rating-stars>
            <strong>{{ shop.score == null ? "暂无评分" : (shop.score / 10).toFixed(1) }}</strong>
          </div>
          <p>{{ typeName(shop.type_id) }}<span v-if="shop.area || shop.address"> · {{ shop.area || shop.address }}</span></p>
          <p class="recommend-reason">{{ shop.reason }}<span v-if="distance(shop.distance_m)"> · {{ distance(shop.distance_m) }}</span></p>
        </div>
      </a>
    </section>`,
};
