import { images } from "./api.js";
import { readLocation } from "./shop-recommendations.js";

// 经度 x、纬度 y。Web Mercator 在两极不可用，缺少有效坐标的门店仍可在卡片中查看。
export function coordinates(point) {
  return Number.isFinite(point?.x) && Math.abs(point.x) <= 180
    && Number.isFinite(point.y) && Math.abs(point.y) <= 85.05112878
    ? [point.y, point.x] : null;
}

// 用当前缩放级别的世界像素分组，平移时不重排。放大后按新间距拆分。
// 选中点优先作为组的锚点，始终标在真实坐标上。
export function pinGroups(points, selected) {
  const groups = [];
  const ordered = points.slice().sort((a, b) => Number(b.index === selected) - Number(a.index === selected));
  for (const { x, y, index } of ordered) {
    const group = groups.find(other => Math.abs(x - other.x) < 39 && Math.abs(y - other.y) < 39);
    if (group) group.indices.push(index);
    else groups.push({ x, y, indices: [index] });
  }
  return groups;
}

// 选中店名优先置于图钉上方。空间不足时依次尝试下、左、右侧，仍重叠则只在卡片上显示。
export function captionPlacement(pin, groups, size, name) {
  const width = Math.min(156, name.length * 14 + 24);
  const choices = [
    ["top", 0, -38, pin.x, pin.y - 60],
    ["bottom", 0, 0, pin.x, pin.y + 22],
    ["left", -17, -20, pin.x - 23 - width / 2, pin.y - 20],
    ["right", 17, -20, pin.x + 23 + width / 2, pin.y - 20],
  ];
  for (const [direction, dx, dy, x, y] of choices) {
    const left = x - width / 2, right = x + width / 2;
    if (left < 4 || right > size.x - 4 || y < 20 || y > size.y - 38) continue;
    if (right > size.x - 62 && y < 158) continue;
    if (left < 119 && y > size.y - 87) continue;
    if (groups.some(other => other !== pin && Math.abs(other.x - x) < width / 2 + 23
        && Math.abs(other.y - 20 - y) < 40)) continue;
    return { direction, offset: [dx, dy] };
  }
  return null;
}

export const ShopMap = {
  props: {
    rows: { type: Array, required: true },
    total: Number,
    point: Object,
    selected: String,
    detailUrl: Function,
    distance: Function,
  },
  data: () => ({ locating: false, position: null, notice: "", failed: false, atMinZoom: false, atMaxZoom: false }),
  computed: {
    current() {
      const index = this.rows.findIndex(shop => String(shop.id) === this.selected);
      return index < 0 ? 0 : index;
    },
    places() {
      return this.rows.map(coordinates);
    },
    mappedCount() {
      return this.places.filter(Boolean).length;
    },
    distances() {
      const here = coordinates(this.position || this.point);
      return this.rows.map((shop, index) => {
        if (this.position && here && this.places[index]) {
          return this.distance(globalThis.L.latLng(here).distanceTo(this.places[index]));
        }
        return this.distance(shop.distance);
      });
    },
  },
  watch: {
    rows() {
      // 追加结果后把新增门店纳入可见区域。
      this.$nextTick(() => {
        this.overview();
        this.revealCard();
      });
    },
    current() {
      this.$nextTick(() => {
        this.revealCard();
        const place = this.places[this.current];
        if (this.map && place) this.map.panInside(place, { padding: [72, 76], animate: false });
        this.renderPins();
      });
    },
  },
  async mounted() {
    try {
      const { mountBase } = await import("./map-base.js");
      if (this._isDestroyed) return;
      const L = globalThis.L;
      const animate = !globalThis.matchMedia?.("(prefers-reduced-motion: reduce)").matches;
      this.map = L.map(this.$refs.canvas, {
        minZoom: 10, maxZoom: 19, zoomControl: false, scrollWheelZoom: false,
        zoomAnimation: animate, fadeAnimation: animate, markerZoomAnimation: animate, inertia: animate,
        center: [30.256, 120.158], zoom: 15,
      });
      this.releaseBase = mountBase(this.map, L);
      this.pins = L.layerGroup().addTo(this.map);
      this.map.on("zoomend", this.renderPins);
      this.showPosition();
      this.overview();
      if (globalThis.ResizeObserver) {
        this.observer = new ResizeObserver(() => {
          this.map?.invalidateSize({ animate: false });
          this.renderPins();
          this.revealCard();
        });
        this.observer.observe(this.$refs.canvas);
      }
    } catch {
      this.failed = true;
    }
    this.revealCard();
  },
  beforeDestroy() {
    clearTimeout(this.scrollTimer);
    this.observer?.disconnect();
    this.releaseBase?.();
    this.map?.remove();
    this.map = null;
  },
  methods: {
    images,
    choose(index) {
      const shop = this.rows[index];
      if (!shop) return;
      if (index === this.current) {
        const place = this.places[index];
        if (place) this.map?.panTo(place, { animate: false });
        this.revealCard();
      } else {
        this.$emit("select", shop.id);
      }
    },
    step(delta) {
      this.choose((this.current + delta + this.rows.length) % this.rows.length);
    },
    revealCard() {
      const list = this.$refs.list;
      const card = list?.children[this.current];
      if (!card) return;
      // 只滚动卡片容器，避免 scrollIntoView 带动页面跳动。
      if (list.scrollWidth > list.clientWidth) {
        list.scrollLeft = card.offsetLeft;
      } else if (card.offsetTop < list.scrollTop || card.offsetTop + card.offsetHeight > list.scrollTop + list.clientHeight) {
        list.scrollTop = card.offsetTop - (list.clientHeight - card.offsetHeight) / 2;
      }
    },
    onScroll() {
      clearTimeout(this.scrollTimer);
      const list = this.$refs.list;
      if (!list || list.scrollWidth <= list.clientWidth || this.rows.length < 2) return;
      this.scrollTimer = setTimeout(() => {
        const nearest = Math.round(list.scrollLeft / list.children[1].offsetLeft);
        if (nearest !== this.current) this.choose(nearest);
      }, 120);
    },
    zoom(delta) {
      if (this.map) this.map.setZoom(this.map.getZoom() + delta);
    },
    overview() {
      if (!this.map) return;
      const bounds = this.places.filter(Boolean);
      if (this.point && coordinates(this.point)) bounds.push(coordinates(this.point));
      if (bounds.length) this.map.fitBounds(bounds, {
        maxZoom: 16, paddingTopLeft: [40, 72], paddingBottomRight: [70, 45], animate: false,
      });
      this.renderPins();
    },
    showPosition() {
      this.dot?.remove();
      const position = coordinates(this.position || this.point);
      if (!position || !this.map) return;
      const L = globalThis.L;
      this.dot = L.marker(position, {
        interactive: false, keyboard: false, title: "我的位置", zIndexOffset: 2000,
        icon: L.divIcon({ className: "place-user-dot", iconSize: [16, 16] }),
      }).addTo(this.map);
    },
    async locate() {
      if (!this.map || this.locating) return;
      this.notice = "";
      if (this.position) {
        this.position = null;
        this.showPosition();
        this.overview();
        return;
      }
      this.locating = true;
      // 仅在本页画出位置、计算距离，不把坐标写入链接或用它重新检索。
      const point = this.point || await readLocation(globalThis.navigator?.geolocation);
      if (!this.map) return;
      this.locating = false;
      const place = coordinates(point);
      if (!place) {
        this.notice = "未能获取当前位置，可继续浏览地图";
        return;
      }
      this.position = point;
      this.showPosition();
      this.map.setView(place, Math.max(this.map.getZoom(), 15), { animate: false });
    },
    openGroup(indices) {
      let next = indices[0];
      if (next === this.current && indices.length > 1) {
        next = indices.find(i => i > this.current) ?? indices[1];
      }
      this.choose(next);
      // 逐步拆开相近的标记。坐标完全重合或达到最大缩放时仍可轮流选中。
      if (indices.length > 1 && this.map.getZoom() < this.map.getMaxZoom()) {
        this.map.setView(this.places[next], this.map.getZoom() + 2, { animate: false });
      }
    },
    renderPins() {
      if (!this.map || !this.pins) return;
      const L = globalThis.L;
      this.atMinZoom = this.map.getZoom() <= this.map.getMinZoom();
      this.atMaxZoom = this.map.getZoom() >= this.map.getMaxZoom();
      this.pins.clearLayers();
      const points = [];
      this.places.forEach((place, index) => {
        if (!place) return;
        const { x, y } = this.map.latLngToContainerPoint(place);
        points.push({ x, y, index });
      });
      const groups = pinGroups(points, this.current);
      for (const group of groups) {
        const { indices } = group;
        const index = indices[0];
        const current = index === this.current;
        const grouped = indices.length > 1;
        const name = this.rows[index].name || "门店 " + (index + 1);
        const title = grouped ? indices.length + " 家门店，点击展开或切换" : name;
        const icon = L.divIcon({
          className: "place-pin" + (current ? " active" : "") + (grouped ? " grouped" : ""),
          html: grouped ? indices.length + " 家" : String(index + 1),
          iconSize: [34, 34], iconAnchor: [17, 37],
        });
        const marker = L.marker(this.places[index], {
          icon, title, zIndexOffset: current ? 1000 : 0, riseOnHover: true,
        }).addTo(this.pins);
        const element = marker.getElement();
        element.setAttribute("aria-label", title);
        element.setAttribute("aria-pressed", String(current));
        element.addEventListener("keydown", event => {
          if (event.key !== "Enter" && event.key !== " ") return;
          event.preventDefault();
          event.stopPropagation();
          this.openGroup(indices);
          this.$nextTick(() => this.$refs.canvas?.querySelector(".place-pin.active")?.focus({ preventScroll: true }));
        });
        marker.on("click", () => this.openGroup(indices));
        const placement = current && captionPlacement(group, groups, this.map.getSize(), name);
        if (placement) {
          const caption = document.createElement("span");
          caption.textContent = name;
          marker.bindTooltip(caption, {
            ...placement, permanent: true, interactive: false, className: "place-caption", opacity: 1,
          });
        }
      }
    },
  },
  template: `
    <section class="place-browser" aria-label="地图找店">
      <section class="place-stage" aria-label="门店地图">
        <div ref="canvas" class="place-canvas" aria-label="门店分布，可用方向键平移，加减键缩放"></div>
        <template v-if="!failed">
          <div class="place-controls" aria-label="地图操作">
            <button type="button" title="显示全部标记" aria-label="显示全部标记" @click="overview">
              <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 8V3h5m8 0h5v5m0 8v5h-5m-8 0H3v-5"/><circle cx="12" cy="12" r="3"/></svg>
            </button>
            <button type="button" title="放大地图" aria-label="放大地图" :disabled="atMaxZoom" @click="zoom(1)"><i class="el-icon-plus" aria-hidden="true"></i></button>
            <button type="button" title="缩小地图" aria-label="缩小地图" :disabled="atMinZoom" @click="zoom(-1)"><i class="el-icon-minus" aria-hidden="true"></i></button>
          </div>
          <button class="place-locate" type="button" :disabled="locating" :aria-pressed="String(!!position)" @click="locate">
            <i :class="locating ? 'el-icon-loading' : 'el-icon-aim'" aria-hidden="true"></i>
            {{ locating ? "定位中" : position ? "返回门店" : "我的位置" }}
          </button>
        </template>
        <div v-if="failed" class="place-unavailable" role="status">地图暂时无法加载，仍可查看门店卡片</div>
        <p v-else-if="notice || !places[current]" class="place-notice" role="status">
          {{ notice || "这家店暂无有效坐标" }}
          <button v-if="notice" type="button" aria-label="关闭提示" @click="notice=''">×</button>
        </p>
      </section>
      <section class="place-panel" aria-label="地图门店">
        <header class="place-heading">
          <span>已加载 <strong>{{ rows.length }}</strong> / {{ total }} 家</span>
          <span v-if="mappedCount < rows.length">可定位 {{ mappedCount }} 家</span>
          <div v-if="rows.length > 1">
            <button type="button" aria-label="上一家门店" @click="step(-1)"><i class="el-icon-arrow-left" aria-hidden="true"></i></button>
            <button type="button" aria-label="下一家门店" @click="step(1)"><i class="el-icon-arrow-right" aria-hidden="true"></i></button>
          </div>
        </header>
        <div ref="list" class="place-cards" @scroll.passive="onScroll">
          <article v-for="(shop,i) in rows" :key="shop.id" class="place-card" :class="{selected:current===i}">
            <button type="button" class="place-pick" :aria-pressed="String(current===i)" :aria-label="'定位门店 ' + shop.name" @click="choose(i)">
              <app-image :src="images(shop.images)[0]" :shop-id="shop.id" :card="true" alt=""></app-image>
              <span class="place-number">{{ i+1 }}</span>
              <span class="place-summary">
                <strong :title="shop.name">{{ shop.name }}</strong>
                <span class="place-meta">
                  <b v-if="shop.score != null"><i class="el-icon-star-on" aria-hidden="true"></i>{{ (shop.score/10).toFixed(1) }}</b>
                  <span v-if="shop.avgPrice != null">人均 ¥{{ shop.avgPrice }}</span>
                  <span v-if="distances[i]">{{ distances[i] }}</span>
                </span>
                <span :title="shop.address">{{ shop.area }} {{ shop.address }}</span>
              </span>
            </button>
            <save-button type="shop" :target-id="shop.id" :detail-path="detailUrl(shop.id)"></save-button>
            <a :href="detailUrl(shop.id)" class="place-open" :aria-label="'进入' + shop.name">进店<i class="el-icon-arrow-right" aria-hidden="true"></i></a>
          </article>
        </div>
      </section>
    </section>`,
};
