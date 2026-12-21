// Java Long 超过安全整数范围时，请求封装会保留十进制字符串。
// 游标、回复目标以及 Vue 的 key 都沿用原值，不能先转 Number 再拼接。
function validId(value) {
  if (typeof value !== "string" && !Number.isSafeInteger(value)) return false;
  const text = String(value);
  return /^[1-9]\d{0,18}$/.test(text) && (text.length < 19 || text <= "9223372036854775807");
}

export const CommentComposer = {
  props: {
    blogId: { type: [String, Number], required: true },
    api: { type: Function, required: true },
    answerId: { type: [String, Number], default: 0 },
    nickname: { type: String, default: "" },
  },
  data() {
    return { draft: "", busy: false, error: "" };
  },
  computed: {
    remaining() {
      // 与 Java 的 codePointCount 一致。按 UTF-16 长度限制会把许多表情误算成两个字符。
      return 255 - Array.from(this.draft.trim()).length;
    },
  },
  mounted() {
    // 只在读者主动点击回复后聚焦，打开笔记时仍从笔记正文开始阅读。
    if (this.answerId) this.$refs.editor.focus();
  },
  beforeDestroy() {
    this.request?.abort();
  },
  methods: {
    async submit() {
      if (this.busy) return;
      const content = this.draft.trim();
      if (!content || this.remaining < 0) {
        this.error = "请输入 1 到 255 个字符。";
        return;
      }
      if (!validId(this.blogId) || (this.answerId !== 0 && !validId(this.answerId))) {
        this.error = "回复目标无效，请刷新后重试。";
        return;
      }
      this.error = "";
      this.busy = true;
      this.request = new AbortController();
      try {
        // 发布根评论时 answerId 为 0。无论回复嵌套多少层，都只传直接上级，
        // 由服务端决定根评论、被回复人和当前作者，避免页面自行拼装错位的关系。
        const result = await this.api("/blog-comments", {
          method: "POST",
          body: { blogId: this.blogId, answerId: this.answerId, content },
          signal: this.request.signal,
        });
        if (this.request.signal.aborted) return;
        this.draft = "";
        this.$emit("posted", result.data);
      } catch (error) {
        // 业务拒绝与网络异常均保留草稿。超时后不要自动重试，服务端可能已经收到了评论。
        if (!this.request.signal.aborted) {
          this.error = error.status ? error.message : "暂未确认发布结果，请先刷新评论再决定是否重试。";
        }
      } finally {
        this.busy = false;
      }
    },
  },
  template: `
    <form class="comment-composer" @submit.prevent="submit">
      <textarea v-model="draft" ref="editor" rows="2" :disabled="busy"
        :aria-label="answerId ? '回复 ' + nickname : '写评论'"
        :placeholder="answerId ? '回复 ' + nickname : '分享你的探店体验，或向作者提个问题…'"
        @input="error = ''"></textarea>
      <div class="comment-tools">
        <span :class="{ 'comment-warning': remaining < 0 }">
          {{ remaining >= 0 ? (255 - remaining) + ' / 255' : '已超出 ' + (-remaining) + ' 个字符' }}
        </span>
        <button v-if="answerId" type="button" class="text-button" :disabled="busy"
          @click="$emit('cancel')">取消</button>
        <button class="button primary small" type="submit" :disabled="busy || !draft.trim() || remaining < 0">
          {{ busy ? '正在发布…' : answerId ? '发布回复' : '发布评论' }}
        </button>
      </div>
      <p v-if="error" role="alert" class="form-error">{{ error }}</p>
    </form>
  `,
};

// 根评论和每个已展开的回复区独立维护游标。加载楼中楼不能推进下一页根评论的起点。
function page(rootId) {
  return { rootId, rows: [], cursor: null, more: true, loading: false, error: "", controller: new AbortController() };
}

function closePage(current) {
  // 浏览器离开、刷新笔记或收起楼层时，终止该页请求。旧响应即使迟到也不能写回新列表。
  current.controller.abort();
  for (const row of current.rows) {
    if (row.replies) closePage(row.replies);
  }
}

function prepare(item) {
  // 与后端脱敏规则一致。遇到非正常状态只留下占位，不渲染原文或操作入口。
  return {
    ...item,
    content: item.status === 0 ? item.content : "",
    reply_count: Number(item.reply_count || 0),
    liked: Number(item.liked || 0),
    busy: false, confirming: false, replying: false, error: "", replies: null,
  };
}

const CommentPager = {
  props: { page: { type: Object, required: true } },
  template: `
    <div v-if="page.loading || page.error || page.more" class="comment-pager">
      <span v-if="page.loading" role="status">正在加载…</span>
      <template v-else>
        <span v-if="page.error" class="form-error" role="alert">{{ page.error }}</span>
        <button type="button" class="text-button" @click="$emit('more')">
          {{ page.error ? '重试' : page.rootId ? '加载更多回复' : '加载更多评论' }}
        </button>
      </template>
    </div>
  `,
};

export const BlogComments = {
  components: { CommentComposer, CommentPager },
  props: {
    api: { type: Function, required: true },
    blogId: { type: [String, Number], required: true },
    // 从消息详情进入时只定位已加载的评论，评论是否仍可见交给原有分页接口判断。
    focusId: { type: String, default: "" },
  },
  data() {
    return { roots: page(0), sort: "latest", notice: "" };
  },
  mounted() {
    this.load(this.roots);
    if (validId(this.focusId)) this.$el.scrollIntoView({ block: "start" });
  },
  beforeDestroy() {
    closePage(this.roots);
  },
  methods: {
    sortBy(sort) {
      if (this.sort === sort) return;
      // 两套排序的游标不能通用。关闭上一页与已展开的楼层，再从新榜的首条开始。
      this.sort = sort;
      return this.refresh();
    },
    async load(current) {
      if (current.loading || !current.more || current.controller.signal.aborted) return;
      current.loading = true;
      current.error = "";
      try {
        // 热门只改变根评论顺序，楼内回复仍按编号倒序。热度相同时由编号决定先后，
        // 翻页要同时携带末条编号和分值，热度为零也不能省略。首页不带任何游标。
        const hot = this.sort === "hot" && current.rootId === 0;
        const params = { blogId: this.blogId };
        if (!hot) params.rootId = current.rootId;
        if (current.cursor) {
          params.before = current.cursor.id;
          if (hot) params.heat = current.cursor.heat;
        }
        const path = hot ? "/blog-comments/hot" : "/blog-comments";
        const { data } = await this.api(path, { params, signal: current.controller.signal });
        if (current.controller.signal.aborted) return;
        if (!Array.isArray(data) || data.some((item) =>
          !validId(item?.id) || String(item.parent_id) !== String(current.rootId) ||
          (hot && (!Number.isSafeInteger(item.heat) || item.heat < 0)))) {
          throw new Error("评论数据不完整，请重试。");
        }
        // 重试时只追加未展示的记录。错误响应既不清空原内容，也不改变已有的分页位置。
        const seen = new Set(current.rows.map((row) => String(row.id)));
        for (const item of data) {
          if ((hot && item.status !== 0) || seen.has(String(item.id))) continue;
          seen.add(String(item.id));
          current.rows.push(prepare(item));
        }
        // 保存服务端原始分页边界。读者本地点赞、回复或删除会改变页面数据，不能据此重算游标。
        const last = data[data.length - 1];
        current.more = data.length === 10 && String(last.id) !== String(params.before);
        if (last) current.cursor = { id: last.id, heat: last.heat };
      } catch (error) {
        if (!current.controller.signal.aborted) current.error = error.message;
      } finally {
        current.loading = false;
      }
    },
    refresh(notice = "") {
      closePage(this.roots);
      this.notice = notice;
      this.roots = page(0);
      return this.load(this.roots);
    },
    toggleReplies(root) {
      if (root.replies) {
        closePage(root.replies);
        root.replies = null;
        return;
      }
      root.replies = page(root.id);
      return this.load(root.replies);
    },
    replied(root, row) {
      // 刷新这一整楼的第一页，保证回复给第三层时仍出现在原根评论下面。
      // 根楼计数包含所有可见后代，只有直接上级的编号进入发布请求。
      row.replying = false;
      root.reply_count++;
      if (root.replies) closePage(root.replies);
      root.replies = page(root.id);
      return this.load(root.replies);
    },
    replyName(root, row) {
      // 最新回复可能先于直接上级加载。此时按后端给出的被回复人显示，
      // 不得把所有回复都误标成回复根评论。补载旧页后再使用真实昵称。
      const parent = String(root.id) === String(row.answer_id) ? root :
        root.replies.rows.find((item) => String(item.id) === String(row.answer_id));
      if (parent && parent.status !== 0) return "已隐藏的评论";
      return parent?.nick_name || (row.reply_user_id ? "用户 " + row.reply_user_id : "读者");
    },
    when(value) {
      const time = new Date(value);
      return !value || Number.isNaN(time.getTime()) ? "" : time.toLocaleString("zh-CN");
    },
    async like(row) {
      if (row.status !== 0 || row.busy) return;
      row.busy = true;
      row.error = "";
      const active = row.is_liked !== 1;
      const { signal } = this.roots.controller;
      try {
        // 发送期望状态，失败时保持原数字。只有成功后才更新本次点击对应的一次变化。
        await this.api("/blog-comments/" + row.id + "/like", {
          method: "PUT", params: { active }, signal,
        });
        if (signal.aborted) return;
        row.liked = Math.max(0, row.liked + (active ? 1 : -1));
        row.is_liked = active ? 1 : 0;
      } catch (error) {
        if (!signal.aborted) row.error = error.message;
      } finally {
        row.busy = false;
      }
    },
    async remove(root, row) {
      if (!row.confirming || row.mine !== 1 || row.status !== 0 || row.busy) return;
      row.busy = true;
      row.error = "";
      const { signal } = this.roots.controller;
      try {
        // 需要本人二次确认。删除只清除当前正文，保留根楼与其他人的回复位置。
        // 当删除的是回复时，根楼的可见回复总数减一，不连带移除其下级。
        await this.api("/blog-comments/" + row.id, { method: "DELETE", signal });
        if (signal.aborted) return;
        row.status = 3;
        row.content = "";
        row.confirming = false;
        if (row !== root) root.reply_count = Math.max(0, root.reply_count - 1);
        else if (this.sort === "hot") {
          // 最新列表保留删除占位，热门列表只展示正常的根评论，删除后立即移出榜单。
          if (root.replies) closePage(root.replies);
          this.roots.rows = this.roots.rows.filter((item) => item !== root);
        }
      } catch (error) {
        if (!signal.aborted) row.error = error.message;
      } finally {
        row.busy = false;
      }
    },
  },
  template: `
    <section class="panel blog-comments" aria-labelledby="comment-heading">
      <div class="panel-heading">
        <h2 id="comment-heading">笔记评论</h2>
        <div class="comment-sort" role="group" aria-label="评论排序">
          <button type="button" class="text-button" :aria-pressed="String(sort === 'latest')"
            @click="sortBy('latest')">最新</button>
          <button type="button" class="text-button" :aria-pressed="String(sort === 'hot')"
            @click="sortBy('hot')">热门</button>
        </div>
        <button class="text-button" type="button" :disabled="roots.loading" @click="refresh()">
          <i class="el-icon-refresh" aria-hidden="true"></i>刷新评论
        </button>
      </div>
      <comment-composer :api="api" :blog-id="blogId" @posted="refresh('评论已发布')"></comment-composer>
      <p v-if="sort === 'hot'" class="comment-notice">热度 = 根评论点赞数 × 3 + 有效回复数。同分时新评论在前，刷新后重新排序。</p>
      <p v-if="notice" role="status" class="comment-notice">{{ notice }}</p>
      <p v-if="!roots.rows.length && !roots.loading && !roots.error" class="inline-empty">还没有评论，来聊聊你的感受吧。</p>
      <article v-for="root in roots.rows" :key="root.id" class="comment-thread">
        <div v-for="row in root.replies ? [root].concat(root.replies.rows) : [root]" :key="row.id"
          class="comment-item" :class="{ 'comment-child': row !== root, 'comment-target': row.status === 0 && String(row.id) === focusId }">
          <template v-if="row.status === 0">
            <div class="comment-byline">
              <strong>{{ row.nick_name || '读者' }}</strong><span v-if="row.mine === 1">我</span>
              <span v-if="row === root && sort === 'hot'">热度 {{ row.liked * 3 + row.reply_count }}</span>
              <template v-if="row !== root">回复 <strong>{{ replyName(root, row) }}</strong></template>
              <time>{{ when(row.create_time) }}</time>
            </div>
            <p class="comment-body">{{ row.content }}</p>
            <div v-if="row.confirming" class="comment-tools">
              确认删除这条评论？已有回复会保留。
              <button type="button" class="text-button" :disabled="row.busy" @click="row.confirming = false">取消</button>
              <button type="button" class="text-button" :disabled="row.busy" @click="remove(root, row)">确认删除</button>
            </div>
            <div v-else-if="!row.replying" class="comment-tools">
              <button type="button" class="text-button" :disabled="row.busy"
                :aria-pressed="String(row.is_liked === 1)" @click="like(row)">
                <i class="el-icon-thumb" aria-hidden="true"></i>{{ row.is_liked === 1 ? '已赞' : '点赞' }} {{ row.liked }}
              </button>
              <button type="button" class="text-button" :disabled="row.busy"
                @click="row.replying = true; row.error = ''">回复</button>
              <button v-if="row.mine === 1" type="button" class="text-button" :disabled="row.busy"
                @click="row.confirming = true; row.error = ''">删除</button>
            </div>
            <comment-composer v-else :api="api" :blog-id="blogId" :answer-id="row.id"
              :nickname="row.nick_name || '读者'" @cancel="row.replying = false"
              @posted="replied(root, row)"></comment-composer>
            <p v-if="row.error" class="form-error" role="alert">{{ row.error }}</p>
          </template>
          <p v-else class="muted">{{ row.status === 3 ? '此评论已删除' : '此评论暂不可见' }}</p>
          <button v-if="row === root && (root.reply_count || root.replies)" class="text-button thread-toggle"
            type="button" :aria-expanded="String(!!root.replies)" @click="toggleReplies(root)">
            {{ root.replies ? '收起回复' : '展开 ' + root.reply_count + ' 条回复' }}
            <i :class="root.replies ? 'el-icon-arrow-up' : 'el-icon-arrow-down'" aria-hidden="true"></i>
          </button>
        </div>
        <comment-pager v-if="root.replies" :page="root.replies" @more="load(root.replies)"></comment-pager>
      </article>
      <comment-pager :page="roots" @more="load(roots)"></comment-pager>
    </section>
  `,
};
