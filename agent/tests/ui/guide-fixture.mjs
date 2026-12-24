import assert from "node:assert/strict";
import { setImmediate } from "node:timers/promises";
import { resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

// 在组合版前端和开发目录使用同一组用例。只替换浏览器外壳、时钟和 HTTP 对端，
// 让真实的 guide、鉴权封装、SSE 解码和补查逻辑共同处理同一轮消息。
export const frontend = process.env.CITYLENS_FRONTEND || fileURLToPath(new URL("../../../frontend", import.meta.url));
let serial = 0;

export async function start(t, { progress = true, status = 200, message = "美食，必须有包厢", root = frontend } = {}) {
  const requests = [];
  const browser = { token: "fixture-login", requests };
  const panel = { open: false, showModal() { this.open = true; }, close() { this.open = false; } };
  function Vue({ data, methods, computed }) {
    Object.assign(this, data(), methods, {
      $refs: { panel, close: { focus() {} }, launch: { focus() {} } },
      $nextTick(fn) { fn(); },
    });
    for (const [key, get] of Object.entries(computed)) Object.defineProperty(this, key, { get });
    browser.vm = this;
  }
  const globals = {
    location: { pathname: "/" }, sessionStorage: { getItem: () => browser.token }, Vue,
    window: { Vue, HTMLDialogElement: true, addEventListener() {} },
    document: {
      hidden: false, createElement() { return {}; }, body: { append() {} },
      head: { append(style) { style.onload(); } },
      addEventListener(type, listener) { if (type === "visibilitychange") browser.visibility = listener; },
    },
    async fetch(url, options) {
      if (url === "/assets/agent/config.json") return Response.json({ enabled: true, progress });
      const req = { url, ...options, body: options.body && JSON.parse(options.body) };
      requests.push(req);
      if (url.endsWith("/events")) {
        if (status !== 200) return new Response(null, { status });
        return new Response(new ReadableStream({
          start(controller) {
            browser.send = (stage, sequence, fields) => {
              const data = { clientTurnId: requests[0].body.clientTurnId, stage, sequence, ...fields };
              const line = "event: progress\r\ndata: " + JSON.stringify(data) + "\r\n\r\n";
              controller.enqueue(new TextEncoder().encode(line));
            };
            browser.disconnect = () => controller.error(Error("network down"));
          },
          cancel() { browser.cancelled = true; },
        }), { headers: { "Content-Type": "text/event-stream;charset=UTF-8" } });
      }
      return new Promise((resolve, reject) => {
        req.fail = () => reject(Error("network down"));
        req.reject = code => resolve(new Response(null, { status: code }));
        req.finish = (fields) => resolve(Response.json({ success: true, data: {
          clientTurnId: req.body?.clientTurnId ?? url.split("/").at(-1), executionState: "completed", status: "ok",
          sessionId: "session-1", version: 1, text: "完整结果", ...fields,
        } }));
      });
    },
  };
  const previous = Object.getOwnPropertyDescriptors(globalThis);
  Object.assign(globalThis, globals);
  t.after(() => {
    for (const key of Object.keys(globals)) {
      if (previous[key]) Object.defineProperty(globalThis, key, previous[key]);
      else delete globalThis[key];
    }
  });
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval"] });
  browser.advance = async ms => { t.mock.timers.tick(ms); await setImmediate(); };
  await import(pathToFileURL(resolve(root, "scripts/agent/guide.js")) + "?test=" + ++serial);
  await setImmediate();
  browser.vm.open();
  browser.vm.request(message);
  assert.equal(requests[0].method, "POST");
  return browser;
}
