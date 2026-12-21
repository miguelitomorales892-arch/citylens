// 热门流中不同笔记可能共用封面，同一批次内将重复封面排在后面。
// 分页边界、关注流顺序以及每篇笔记的独立点赞和详情入口都保留。
export function spreadCovers(rows) {
  const seen = new Set();
  const first = [], rest = [];
  for (const row of rows) {
    const cover = row.images?.split(",")[0]?.trim();
    (cover && seen.has(cover) ? rest : first).push(row);
    seen.add(cover);
  }
  return first.concat(rest);
}

// 列表投影可能省略 isLike。用详情补齐再发送目标状态，避免已赞笔记首次点击仍为点赞。
export async function toggleNoteLike(api, blog) {
  const detail = () => api("/blog/" + blog.id).then((result) => result.data);
  const current = blog.isLike ?? (await detail()).isLike;
  if (typeof current !== "boolean") throw new Error("无法确认点赞状态，请刷新后重试");
  await api("/blog/like/" + blog.id + "/state", {
    method: "PUT", params: { liked: !current },
  });
  return detail();
}

// 热度由服务端按时间窗聚合。没有数据时不拿评分榜冒充热榜，保留重试入口。
export const ShopRanking = {
  props: { api: Function },
  data: () => ({ minutes: 60, rows: [], busy: false, error: "" }),
  mounted() { this.load(60); },
  beforeDestroy() { this.pending?.abort(); },
  methods: {
    async load(minutes) {
      this.pending?.abort();
      const request = new AbortController();
      this.pending = request;
      this.minutes = minutes;
      this.busy = true;
      this.error = "";
      this.rows = [];
      try {
        const { data } = await this.api("/shop/hot-ranking", {
          params: { windowMinutes: minutes, limit: 6 }, signal: request.signal,
        });
        if (!request.signal.aborted) this.rows = data || [];
      } catch (error) {
        if (!request.signal.aborted) this.error = error.message;
      } finally {
        if (!request.signal.aborted) this.busy = false;
      }
    },
  },
  template: `
    <section class="ranking" aria-label="店铺热度榜" :aria-busy="String(busy)">
      <div role="group" aria-label="热度统计时长">
        <button v-for="n in [60, 5]" :key="n" class="text-button" type="button"
          :aria-pressed="String(minutes === n)" @click="load(n)">近 {{ n }} 分钟</button>
        <button type="button" class="text-button" :disabled="busy" @click="load(minutes)">
          <i class="el-icon-refresh" aria-hidden="true"></i>刷新
        </button>
      </div>
      <p v-if="busy || error || !rows.length" role="status" class="recommend-note">
        {{ busy ? '正在更新热榜…' : error || '这段时间还没有店铺上榜。' }}
      </p>
      <a v-for="(shop, index) in rows" :key="shop.shop_id" :href="'/shop-detail.html?id=' + shop.shop_id">
        <b>{{ index + 1 }}</b><span>{{ shop.name }}</span><small>热度 {{ shop.heat }}</small>
      </a>
    </section>`,
};
