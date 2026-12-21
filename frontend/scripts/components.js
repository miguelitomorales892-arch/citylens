import { cardSources, editorialPhoto } from "./city-guide.js";
import { imagePath, images, money } from "./api.js";

Vue.component("app-image", {
  props: ["src", "alt", "eager", "shopId", "authorId", "card"],
  data() {
    return { failed: false, loaded: false };
  },
  watch: {
    src() {
      this.failed = false;
      this.loaded = false;
    },
  },
  computed: {
    candidates() { return this.card && !this.failed ? cardSources(this.source) : null; },
    source() {
      return this.failed
        ? "/assets/image-placeholder.svg"
        : editorialPhoto(imagePath(this.src), this.shopId, this.authorId);
    },
  },
  template:
    '<img sizes="(max-width: 760px) 53vw, 28vw" :srcset="candidates" :src="source" :alt="alt || \'\'" :loading="eager ? \'eager\' : \'lazy\'" decoding="async" referrerpolicy="no-referrer" :class="{ pending: !loaded && !failed }" @load="loaded = true" @error="failed = true">',
});

Vue.component("blog-card", {
  props: ["blog"],
  computed: {
    photos() { return images(this.blog.images); },
  },
  template: `
    <article class="blog-card">
      <div class="blog-cover">
        <a :href="'/blog-detail.html?id=' + blog.id" class="note-photo" :aria-label="blog.title">
          <app-image :card="true" :src="photos[0]" :shop-id="blog.shopId" :alt="blog.title"></app-image>
          <span v-if="photos.length > 1" class="photo-count">
            <i class="el-icon-picture-outline" aria-hidden="true"></i>{{ photos.length }}
          </span>
        </a>
        <save-button type="blog" :target-id="blog.id"></save-button>
        <a v-if="blog.placeName" class="note-place" :href="'/shop-detail.html?id=' + blog.shopId"
          :aria-label="'查看店铺：' + blog.placeName">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M20 10c0 5-8 12-8 12S4 15 4 10a8 8 0 1 1 16 0Z"/><circle cx="12" cy="10" r="2.8"/></svg>{{blog.placeName}}
        </a>
      </div>
      <div class="blog-card-body">
        <a :href="'/blog-detail.html?id=' + blog.id" class="blog-card-title" :title="blog.title">{{ blog.title }}</a>
        <div class="blog-card-footer">
          <a :href="'/other-info.html?id=' + blog.userId" class="author">
            <app-image :author-id="blog.userId" :src="blog.icon || '/assets/avatar.svg'" alt=""></app-image>
            <span>{{ blog.name || '探店记录员' }}</span>
          </a>
          <a class="comment-count" :href="'/blog-detail.html?id=' + blog.id + '#comment-heading'"
            :aria-label="'查看评论：' + blog.title"><i class="el-icon-chat-round" aria-hidden="true"></i>{{ blog.comments || 0 }}</a>
          <button class="like-button" :class="{ liked: blog.isLike }" :disabled="blog.busy" :aria-pressed="!!blog.isLike" :aria-label="(blog.isLike ? '取消点赞：' : '点赞：') + blog.title" @click="$emit('like', blog)">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true">
              <path d="M12 21C10 19 2 14 2 8a5.5 5.5 0 0 1 10-3 5.5 5.5 0 0 1 10 3c0 6-8 11-10 13Z"/>
            </svg><span>{{ blog.liked || 0 }}</span>
          </button>
        </div>
      </div>
    </article>`,
});

Vue.component("rating-stars", {
  props: ["score"],
  computed: {
    fill() {
      return Math.max(0, Math.min(100, Number(this.score || 0) * 2)) + "%";
    },
  },
  template:
    '<span class="rating-stars" aria-hidden="true">★★★★★<span :style="{ width: fill }">★★★★★</span></span>',
});

Vue.component("voucher-card", {
  props: ["voucher", "shopName", "busy", "api"],
  data() {
    return { latest: null, now: Date.now(), clockOffset: null, checking: false };
  },
  watch: {
    voucher: { deep: true, immediate: true, handler: "reset" },
  },
  beforeDestroy() {
    this.stop();
  },
  computed: {
    item() {
      return this.latest || this.voucher;
    },
    period() {
      if (this.item.type !== 1) return null;
      const start = voucherTime(this.item.beginTime, this.clockOffset);
      const end = voucherTime(this.item.endTime, this.clockOffset);
      if (!(start < end)) return null;
      return { start, end, text: voucherWindow(start, end) };
    },
    unavailable() {
      const v = this.item;
      if (v.status != null && v.status !== 1) return "暂不可领";
      if (v.type === 1) {
        if (!this.period) return "暂不可领";
        if (this.now < this.period.start) return "未开始";
        if (this.now > this.period.end) return "已过期";
        if (v.stock === 0) return "已售罄";
        if (!Number.isInteger(v.stock) || v.stock < 0) return "暂不可领";
      }
      // 库存大于零时 Redis 也可能已预占完毕，按钮必须等到接口明确放行。
      return v.orderable === true && (v.type === 0 || v.type === 1) ? "" : "暂不可领";
    },
    available() {
      return !this.checking && !this.unavailable;
    },
    label() {
      if (this.busy) return "正在提交…";
      if (this.checking) return "正在确认…";
      if (this.unavailable) return this.unavailable;
      if (this.item.type === 1) return "限时抢购";
      return this.item.payValue === 0 ? "立即领取" : "购买优惠券";
    },
  },
  methods: {
    money,
    stop() {
      clearTimeout(this.boundaryTimer);
      this.controller?.abort();
    },
    async reset() {
      this.stop();
      this.latest = null;
      this.checking = false;
      if (this.voucher.type !== 1) return;
      const controller = this.controller = new AbortController();
      if (this.api) {
        this.checking = true;
        const offset = await voucherClock(this.api);
        if (controller.signal.aborted) return;
        this.clockOffset = offset;
        this.checking = false;
      }
      this.schedule();
    },
    schedule() {
      clearTimeout(this.boundaryTimer);
      this.now = Date.now();
      const window = this.period;
      if (!window || this.now > window.end) return;
      // Vue 不会跟踪 Date.now()。只在开抢和结束时更新，避免每张卡每秒轮询。
      // 服务端允许结束时刻本身，下一毫秒才过期。超长活动分段计时，避免定时器溢出。
      const upcoming = this.now < window.start;
      const boundary = upcoming ? window.start : window.end + 1;
      this.boundaryTimer = setTimeout(() => {
        this.schedule();
        if (upcoming && this.now >= window.start && this.now <= window.end && this.api) {
          this.refresh();
        }
      }, Math.min(boundary - this.now, 2147483647));
    },
    async refresh() {
      // 开抢前拿到的 orderable 通常是 false。到时只补查同一店铺的在售券，不自动提交订单。
      const { signal } = this.controller;
      const { id, shopId } = this.item;
      this.checking = true;
      try {
        const { data } = await this.api("/voucher/list/" + shopId, { quiet: true, signal });
        if (signal.aborted) return;
        const row = data.find((v) => String(v.id) === String(id) && String(v.shopId) === String(shopId) && v.type === 1);
        this.latest = row || { ...this.item, orderable: false };
      } catch {
        if (!signal.aborted) this.latest = { ...this.item, orderable: false };
      } finally {
        if (!signal.aborted) {
          this.checking = false;
          this.schedule();
        }
      }
    },
    claim() {
      // 后台标签页的定时器可能延迟，点击时再检查时间及提交状态。
      this.now = Date.now();
      if (this.available && !this.busy) this.$emit("claim", this.item);
    },
  },
  template: `
    <article class="voucher-card" :id="'voucher-' + voucher.id" tabindex="-1" :aria-label="item.title">
      <a v-if="voucher.cover" class="voucher-cover" :href="'/shop-detail.html?id=' + item.shopId" :aria-label="shopName">
        <app-image :src="voucher.cover" :shop-id="voucher.shopId" alt=""></app-image>
        <span>{{ item.type === 1 ? '限时抢购' : item.payValue === 0 ? '免费领取' : '到店抵扣' }}</span>
      </a>
      <div class="voucher-main">
        <a v-if="shopName" :href="'/shop-detail.html?id=' + item.shopId" class="eyebrow">{{ shopName }}</a>
        <h3>{{ item.title }}</h3>
        <p>{{ item.subTitle || '使用规则详见店铺说明' }}</p>
        <p v-if="period" class="voucher-window">抢购时间 {{ period.text }}</p>
        <div class="voucher-price">¥<strong>{{ money(item.payValue) }}</strong>
          <span>价值 ¥{{ money(item.actualValue) }}</span>
          <span v-if="item.type === 1" class="tag">限时券<template v-if="item.stock != null && item.stock >= 0"> · 剩余 {{ item.stock }} 张</template></span>
        </div>
      </div>
      <button class="button primary" type="button" :disabled="!available || busy" @click="claim">{{ label }}</button>
    </article>`,
});

// 券接口返回不带时区的 LocalDateTime。用同页共享的一次服务器读数估算时差，
// 将开抢/结束时间换算为浏览器当地时间。无法校准时仍按本地时间展示，服务端负责最终准入。
const voucherClocks = new WeakMap();
function voucherClock(api) {
  if (!voucherClocks.has(api)) {
    const clock = (async () => {
      try {
        const { data } = await api("/voucher/manage/capabilities", { quiet: true });
        const timestamp = Date.parse(data.server_time + "Z");
        return Number.isFinite(timestamp) ? timestamp - Date.now() : null;
      } catch {
        return null;
      }
    })();
    voucherClocks.set(api, clock);
  }
  return voucherClocks.get(api);
}

function voucherTime(value, offset) {
  if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}T/.test(value)) return NaN;
  if (offset == null || /(?:Z|[+-]\d{2}:\d{2})$/.test(value)) return Date.parse(value);
  return Date.parse(value + "Z") - offset;
}

function voucherWindow(start, end) {
  const a = new Date(start);
  const b = new Date(end);
  const pad = (n) => String(n).padStart(2, "0");
  const date = (d) => d.getFullYear() + "." + pad(d.getMonth() + 1) + "." + pad(d.getDate());
  const time = (d) => pad(d.getHours()) + ":" + pad(d.getMinutes()) + (d.getSeconds() ? ":" + pad(d.getSeconds()) : "");
  return date(a) + " " + time(a) + " – " + (date(a) === date(b) ? "" : date(b) + " ") + time(b);
}
