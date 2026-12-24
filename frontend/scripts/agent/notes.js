import { createApi } from "../api.js";

const noteId = id => typeof id === "string" && /^[1-9]\d{0,18}$/.test(id);

function read(data) {
  if (!Array.isArray(data?.items) || data.items.length > 8 || typeof data.more !== "boolean"
      || (data.more && !data.items.length)
      || !data.items.every(n => noteId(n?.id) && typeof n.title === "string"
        && typeof n.version === "string" && /^[0-9a-f]{64}$/.test(n.version)
        && typeof n.approved === "boolean" && typeof n.eligible === "boolean"
        && (!n.eligible || (typeof n.text === "string" && n.text.length > 0)))) {
    throw Error("Invalid note list");
  }
  return data.items.map(({ id, title, version, approved, eligible, text }) =>
    ({ id, title, version, approved, eligible, text: eligible ? text : "" }));
}

// 与对话和模型工具分开。授权内容只在管理页短暂展示，换号、离开或关闭面板后清除。
export function createNotes(session, active) {
  const api = createApi({
    tokenProvider: session, onUnauthorized() {},
    fetchImpl: (url, options) => fetch(url, { ...options, mode: "same-origin", redirect: "error" }),
  });
  let request;
  function reset(vm) {
    request?.abort();
    request = null;
    vm.noteAccess = false;
    vm.notePage = null;
  }
  async function probe(vm) {
    reset(vm);
    const controller = request = new AbortController();
    try {
      // 笔记编号大于零。仅探测此站是否开放，不在设置页读取任何笔记。
      const { data } = await api("/agent/notes", { params: { before: "1" }, quiet: true,
        signal: controller.signal, timeoutMs: 3500 });
      if (request === controller && active(vm) && vm.settings && !vm.checkout) {
        vm.noteAccess = read(data).length === 0;
      }
    } catch {
      // 未启用或暂时不可用时，现有对话授权仍可独立使用。
    }
  }

  async function load(vm, before, item) {
    const controller = request = new AbortController();
    const live = () => request === controller && active(vm) && !!vm.notePage;
    const signal = controller.signal;
    vm.notePage = { busy: true, items: [], message: item ? "正在更新授权…" : "正在读取笔记…" };
    try {
      let message = "";
      if (item) {
        const body = { id: item.id, version: item.version, action: item.approved ? "revoke" : "grant" };
        await api("/agent/notes", { method: "POST", body, signal, quiet: true, timeoutMs: 5000 });
        if (!live()) return;
        message = item.approved ? "已撤回，后续查询不再引用这篇笔记。" : "已授权，同步完成后可以引用。";
      }
      const { data } = await api("/agent/notes", { params: { before }, signal, quiet: true, timeoutMs: 4000 });
      if (!live()) return;
      const items = read(data);
      vm.notePage = { before, items, message, more: data.more, busy: false };
    } catch (error) {
      if (!live()) return;
      const message = error.status === 409 ? "笔记或授权已变化，请刷新后重新核对。"
        : "暂时无法核实当前授权。请刷新后再确认，切勿重复提交。";
      vm.notePage = { before, items: [], message, busy: false, failed: true };
    }
  }
  return {
    reset, probe,
    open(vm) {
      if (!active(vm) || !vm.noteAccess || vm.notePage) return;
      load(vm);
      vm.$nextTick(() => vm.$refs.notes?.focus());
    },
    list(vm, before) {
      if (!active(vm) || !vm.notePage || vm.notePage.busy || (before && !noteId(before))) return;
      load(vm, before);
    },
    change(vm, item) {
      const page = vm.notePage;
      if (!active(vm) || !page || page.busy || !page.items.includes(item)
          || !(item.approved || item.eligible)) return;
      load(vm, page.before, item);
    },
  };
}

export const GuideNotes = {
  props: ["page"],
  data: () => ({ selected: null }),
  watch: { page() { this.selected = null; } },
  template: `
    <section class="cl-guide-diagnosis" aria-label="我的笔记授权">
      <button class="cl-guide-refresh" @click="$emit('back')">返回对话</button>
      <h3 class="cl-guide-intro">我的笔记授权</h3>
      <p>逐篇授权后，本站会在本机建立索引。所有用户找店时都可能看到正文片段，内容不会发送给外部模型。授权持续到你撤回，清空对话不影响授权。</p>
      <p v-if="page.message" class="cl-guide-muted" role="status">{{ page.message }}</p>
      <p v-if="!page.busy && !page.failed && !page.items.length" class="cl-guide-muted">暂无笔记。</p>
      <div v-if="selected && page.items.includes(selected)" class="cl-guide-choices">
        <b>{{ selected.title }}</b>
        <p style="white-space:pre-wrap">{{ selected.text }}</p>
        <p>请确认以上正文适合公开引用，且没有个人信息。</p>
        <button @click="$emit('change', selected)">确认授权这篇笔记</button>
        <button @click="selected = null">取消</button>
      </div>
      <div v-else-if="!page.busy">
        <div class="cl-guide-choices">
          <button v-for="item in page.items" :key="item.id" :disabled="!item.approved && !item.eligible"
            @click="item.approved ? $emit('change', item) : selected = item">
            <b>{{ item.title }}</b>
            <span>{{ item.approved ? '撤回授权' : item.eligible ? '查看正文并授权' : '暂不支持授权' }}</span>
          </button>
        </div>
        <p v-if="page.items.some(item => !item.eligible)" class="cl-guide-muted">仅支持简短的纯中文笔记，不能含有联系方式、指令等内容。正文变化后请先撤回再重新授权。</p>
        <button class="cl-guide-refresh" @click="$emit('list', page.before)">刷新</button>
        <button v-if="page.before" class="cl-guide-refresh" @click="$emit('list')">回到首页</button>
        <button v-if="page.more" class="cl-guide-refresh" @click="$emit('list', page.items.at(-1).id)">下一页</button>
      </div>
    </section>
  `,
};
