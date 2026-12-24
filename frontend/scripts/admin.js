import { ApiError, createApi } from "./api.js";
import { adminSession } from "./admin-access.js";

const gate = document.getElementById("gate");
const workspace = document.getElementById("workspace");
const retry = document.getElementById("retry");
const message = document.getElementById("gate-text");
const token = () => sessionStorage.getItem("token");
let owner;
let controller;
let view;

function closeWorkspace(text, retryable = false) {
  controller?.abort();
  controller = null;
  workspace.hidden = true;
  view?.$destroy();
  view = null;
  workspace.replaceChildren();
  document.title = "觅城 CityLens";
  gate.hidden = false;
  message.textContent = text;
  retry.hidden = !retryable;
}

function login() {
  closeWorkspace("请先登录");
  const back = "/admin.html" + location.hash;
  location.replace("/login.html?return=" + encodeURIComponent(back));
}

function deny() {
  closeWorkspace("当前账号没有访问权限");
}

// 旧会话的异步结果和失败回调不得污染新账号。所有组件共用同一会话边界。
function guardedApi(session) {
  const request = createApi({
    tokenProvider: token,
    onUnauthorized() {
      if (session.signal.aborted || owner !== token()) return;
      sessionStorage.removeItem("token");
      login();
    },
  });
  return async function guarded(path, options = {}) {
    if (session.signal.aborted || owner !== token()) {
      if (!session.signal.aborted) deny();
      throw new ApiError("登录身份已变更", 403);
    }
    try {
      const result = await request(path, options);
      if (session.signal.aborted || owner !== token()) throw new ApiError("登录身份已变更", 403);
      return result;
    } catch (error) {
      if (error.status === 403 && !session.signal.aborted) deny();
      throw error;
    }
  };
}

async function enter() {
  closeWorkspace("正在确认访问权限…");
  owner = token();
  if (!owner) return login();
  const session = controller = new AbortController();
  const api = guardedApi(session);
  try {
    const userId = await adminSession(api, session.signal);
    if (session.signal.aborted) return;
    if (!userId || owner !== token()) return deny();
    // 只有后台会话通过校验后才载入业务界面和表单。
    const { mount } = await import("./admin-workspace.js");
    if (session.signal.aborted) return;
    if (owner !== token()) return deny();
    view = mount(workspace, api, userId);
    workspace.hidden = false;
    gate.hidden = true;
  } catch (error) {
    if (!session.signal.aborted) closeWorkspace(error.authUnavailable ? error.message : "无法确认访问权限，请稍后再试。", true);
  }
}

retry.addEventListener("click", enter);
window.addEventListener("pagehide", () => closeWorkspace("正在确认访问权限…"));
window.addEventListener("pageshow", (event) => { if (event.persisted) enter(); });
window.addEventListener("storage", () => { if (owner !== token()) enter(); });
document.addEventListener("visibilitychange", async () => {
  if (!view) return;
  if (document.hidden) {
    workspace.hidden = true;
    return;
  }
  if (owner !== token()) return enter();
  const session = controller;
  try {
    const allowed = await adminSession(guardedApi(session), session.signal);
    if (session.signal.aborted) return;
    if (!allowed || allowed !== view.userId) return deny();
    workspace.hidden = document.hidden;
  } catch (error) {
    if (!session.signal.aborted) closeWorkspace(error.authUnavailable ? error.message : "访问权限需要重新确认", true);
  }
});
enter();
