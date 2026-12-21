// 个人页在退出登录或进入浏览器前进/后退缓存时由父组件卸载。
// 每个组件独立取消自己的请求，签到、兴趣和关注状态互不依赖。
const profileRequest = {
  props: { api: { type: Function, required: true } },
  created() {
    this.pending = new AbortController();
  },
  beforeDestroy() {
    this.pending.abort();
  },
};

function validId(id) {
  if (typeof id !== "string" && !Number.isSafeInteger(id)) return false;
  const value = String(id);
  return /^[1-9]\d{0,18}$/.test(value) && (value.length < 19 || value <= "9223372036854775807");
}

export const DailySign = {
  mixins: [profileRequest],
  data() {
    return { count: null, busy: false, error: "" };
  },
  mounted() {
    this.sync();
  },
  methods: {
    async sync(sign = false) {
      const { signal } = this.pending;
      if (signal.aborted || this.busy || (sign && this.count !== 0)) return;
      this.busy = true;
      this.error = "";
      let submitted = false;
      try {
        if (sign) {
          await this.api("/user/sign", { method: "POST", signal });
          if (signal.aborted) return;
          submitted = true;
        }
        // 后端从今天开始按月倒数，今天未签到时返回 0，不能用上一次计数加一。
        const { data } = await this.api("/user/sign/count", { signal });
        if (signal.aborted) return;
        if (!Number.isInteger(data) || data < 0 || data > 31) throw new Error();
        this.count = data;
      } catch {
        if (signal.aborted) return;
        // POST 可能已成功。下一次重试只查状态，不直接再次写入。
        this.count = null;
        this.error = submitted ? "签到成功，天数待更新" : "暂时无法确认签到状态";
      } finally {
        if (!signal.aborted) this.busy = false;
      }
    },
  },
  template: `
    <div class="daily-sign" :aria-busy="busy">
      <span role="status" v-if="error">{{ error }}</span>
      <span role="status" v-else-if="count != null">本月连续签到 <strong>{{ count }}</strong> 天</span>
      <button class="profile-action" type="button" :class="{ complete: count > 0 }"
        :disabled="busy || count > 0" @click="sync(count === 0)">
        <i :class="count > 0 ? 'el-icon-check' : 'el-icon-date'" aria-hidden="true"></i>
        {{ busy ? '正在确认…' : error ? '重新查询' : count > 0 ? '今日已签到' : '今日签到' }}
      </button>
    </div>`,
};

const activities = {
  VISIT: "浏览", LIKE: "点赞", COMMENT: "评论", CLAIM: "领券",
  ORDER: "下单", PAID: "付款", USE: "核销",
};

export const ProfileInterests = {
  mixins: [profileRequest],
  props: { types: { type: Array, default: () => [] } },
  data() {
    return { rows: [], busy: false, error: "", updated: false, expanded: false };
  },
  mounted() {
    this.load();
  },
  methods: {
    async load(rebuild = false) {
      const { signal } = this.pending;
      if (signal.aborted || this.busy) return;
      this.busy = true;
      this.updated = false;
      this.error = "";
      try {
        // 只在本人主动刷新时重算。两个入口均由服务端根据登录令牌确定归属。
        const { data } = rebuild
          ? await this.api("/user/interests/rebuild", { method: "POST", signal })
          : await this.api("/user/interests", { signal });
        if (signal.aborted) return;
        if (!Array.isArray(data?.interests)) throw new Error();
        this.rows = data.interests.filter((row) => validId(row?.type_id)
          && Number.isFinite(row.score) && row.score > 0);
        this.updated = rebuild;
      } catch {
        if (!signal.aborted) this.error = rebuild ? "更新失败，保留上次结果" : "暂时无法读取兴趣偏好";
      } finally {
        if (!signal.aborted) this.busy = false;
      }
    },
    typeLabel(id) {
      return this.types.find((type) => String(type.id) === String(id))?.name || "分类 " + id;
    },
    reasons(row) {
      return Object.entries(activities)
        .filter(([code]) => Number.isInteger(row.actions?.[code]) && row.actions[code] > 0)
        .map(([code, label]) => label + " " + row.actions[code] + " 次").join(" · ");
    },
  },
  template: `
    <section class="profile-interests" aria-label="我的兴趣偏好" :aria-busy="busy">
      <div class="interest-heading">
        <div>
          <h2>我的兴趣偏好</h2>
          <p>根据近 90 天的探店和互动记录排序，近期记录权重更高。</p>
        </div>
        <button type="button" class="profile-link" :disabled="busy"
          @click="load(!error || rows.length > 0)">
          <i class="el-icon-refresh" aria-hidden="true"></i>
          {{ busy ? "正在读取…" : error ? "重试" : "更新偏好" }}
        </button>
      </div>
      <p v-if="error || updated" role="status">{{ error || "偏好已更新" }}</p>
      <div class="interest-grid" v-if="rows.length">
        <a v-for="row in expanded ? rows : rows.slice(0, 3)" :key="row.type_id"
          :href="'/shop-list.html?type=' + row.type_id">
          <strong>{{ typeLabel(row.type_id) }} <i class="el-icon-right" aria-hidden="true"></i></strong>
          <span class="interest-meter" aria-hidden="true">
            <span :style="{ width: Math.min(100, 100 * row.score / rows[0].score) + '%' }"></span>
          </span>
          <small>{{ reasons(row) }}</small>
        </a>
      </div>
      <p v-else-if="!busy && !error">还没有兴趣记录。<a class="profile-link" href="/shop-list.html">去逛逛好店</a></p>
      <button v-if="rows.length > 3" class="profile-link" type="button"
        :aria-expanded="String(expanded)" @click="expanded = !expanded">
        {{ expanded ? "收起" : "查看全部 " + rows.length + " 个分类" }}
      </button>
    </section>`,
};

const authorProps = { authorId: { type: [Number, String], required: true } };

export const ProfileBio = {
  mixins: [profileRequest],
  props: authorProps,
  data() {
    return { city: "", intro: "" };
  },
  mounted() {
    this.load();
  },
  methods: {
    async load() {
      const { signal } = this.pending;
      if (signal.aborted || !validId(this.authorId)) return;
      try {
        const { data } = await this.api("/user/info/" + this.authorId, { signal });
        if (signal.aborted || String(data?.userId) !== String(this.authorId)) return;
        this.city = data.city || "";
        this.intro = data.introduce || "";
      } catch {
        // 简介属于可选信息，缺少资料时仍可查看笔记。
      }
    },
  },
  template: `
    <div class="profile-bio" v-if="city || intro">
      <span v-if="city"><i class="el-icon-location-outline" aria-hidden="true"></i> {{ city }}</span>
      {{ intro }}
    </div>`,
};

export const AuthorConnections = {
  mixins: [profileRequest],
  props: authorProps,
  data() {
    return {
      following: null, busy: false, failed: false,
      expanded: false, common: null, loading: false, commonError: false,
    };
  },
  mounted() {
    this.sync();
  },
  methods: {
    async sync(change = false) {
      const { signal } = this.pending;
      if (signal.aborted || this.busy || !validId(this.authorId)) return;
      this.busy = true;
      this.failed = false;
      try {
        if (change && this.following !== null) {
          const next = !this.following;
          await this.api("/follow/" + this.authorId + "/" + next, { method: "PUT", signal });
          if (!signal.aborted) this.following = next;
        } else {
          const { data } = await this.api("/follow/or/not/" + this.authorId, { signal });
          if (typeof data !== "boolean") throw new Error();
          if (!signal.aborted) this.following = data;
        }
      } catch {
        if (signal.aborted) return;
        this.following = null;
        this.failed = true;
      } finally {
        if (!signal.aborted) this.busy = false;
      }
    },
    async showCommon() {
      this.expanded = !this.expanded;
      const { signal } = this.pending;
      if (signal.aborted || !this.expanded || this.loading || this.common || !validId(this.authorId)) return;
      this.loading = true;
      this.commonError = false;
      try {
        const { data } = await this.api("/follow/common/" + this.authorId, { signal });
        if (!Array.isArray(data)) throw new Error();
        if (!signal.aborted) this.common = data.filter((user) => validId(user?.id));
      } catch {
        if (!signal.aborted) this.commonError = true;
      } finally {
        if (!signal.aborted) this.loading = false;
      }
    },
  },
  template: `
    <div class="author-connections">
      <div class="connection-actions">
        <button type="button" class="profile-link" :aria-expanded="String(expanded)" @click="showCommon">
          共同关注 <i :class="expanded ? 'el-icon-arrow-up' : 'el-icon-arrow-down'" aria-hidden="true"></i>
        </button>
        <button type="button" class="profile-action" :class="{ complete: following }"
          :disabled="busy" @click="sync(true)">
          {{ busy ? '正在确认…' : failed ? '重查关注状态' : following ? '取消关注' : '关注作者' }}
        </button>
      </div>
      <div v-if="expanded" class="common-authors" role="status">
        <span v-if="loading">正在查找共同关注…</span>
        <span v-else-if="commonError">查询失败，请重新展开。</span>
        <span v-else-if="!common || !common.length">暂时没有共同关注的作者。</span>
        <a v-for="user in common" :key="user.id" :href="'/other-info.html?id=' + user.id">
          <app-image :src="user.icon || '/assets/avatar.svg'" :author-id="user.id" alt=""></app-image>
          {{ user.nickName || '探店作者' }}
        </a>
      </div>
    </div>`,
};
