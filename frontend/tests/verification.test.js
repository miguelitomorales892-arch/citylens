import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { createApi } from "../scripts/api.js";

// 直接用项目随附的 Vue 2 实例化表单，保留真实的 props、计算属性与事件。
// 只替换网络出口，实际请求仍经过 createApi，便于检查 URL、请求体和会话令牌。
const context = { clearInterval, setInterval };
for (const file of ["vendor/vue.js", "scripts/verification-form.js"]) {
  const source = readFileSync(new URL("../" + file, import.meta.url), "utf8");
  runInNewContext(source, context);
}
const VerificationForm = context.Vue.component("verification-form");

function fixture(t, binding = false, reply = () => ({ success: true })) {
  const requests = [];
  const events = [];
  const api = createApi({
    tokenProvider: () => (binding ? "current-session" : null),
    onUnauthorized() {},
    async fetchImpl(url, options) {
      requests.push({
        url,
        method: options.method,
        body: options.body && JSON.parse(options.body),
        token: options.headers.authorization,
      });
      return new Response(JSON.stringify(await reply(url)));
    },
  });
  const form = new VerificationForm({ propsData: { binding, api } });
  form.$on("logged-in", (token) => events.push(["logged-in", token]));
  form.$on("bound", () => events.push(["bound"]));
  // 触发组件的定时器回收，避免用例结束后进程仍等待 60 秒。
  t.after(() => form.$destroy());
  return { form, requests, events };
}

test("手机号按服务端号段校验，错误输入不请求验证码也不提交登录", async (t) => {
  const { form, requests } = fixture(t);
  const suffix = "0".repeat(8);
  for (const prefix of ["139", "145", "147", "149", "153", "155", "166", "171", "178", "189", "198"]) {
    form.phone = prefix + suffix;
    assert.equal(form.validAccount(), true, prefix);
  }
  for (const prefix of ["12", "144", "146", "154", "15,", "167", "172", "174", "179", "197", "1980"]) {
    form.phone = prefix + suffix;
    form.code = "001234";
    await form.sendCode();
    await form.submit();
    assert.match(form.error, /手机号码/);
    assert.equal(requests.length, 0, prefix);
  }
});

test("手机原有接口保持不变，切换邮箱时清空旧码并分别倒计时", async (t) => {
  const { form, requests, events } = fixture(t, false, () => ({
    success: true,
    data: "phone-session",
  }));
  form.phone = "138" + "0".repeat(8);
  await form.sendCode();
  assert.equal(requests[0].url, "/api/user/code?phone=" + form.phone);
  assert.equal(form.countdown, 60);
  form.code = "001234";
  form.switchChannel("email");
  assert.equal(form.countdown, 0);
  assert.equal(form.code, "");
  form.switchChannel("phone");
  await form.sendCode();
  assert.equal(requests.length, 1);
  form.code = "001234";
  await form.submit();
  assert.equal(requests[1].url, "/api/user/login");
  assert.deepEqual(requests[1].body, { phone: form.phone, code: "001234" });
  assert.deepEqual(events, [["logged-in", "phone-session"]]);
});

test("邮箱登录只提交 LOGIN 用途，重复点击只发一次，验证码保留前导零", async (t) => {
  const { form, requests, events } = fixture(t, false, () => ({
    success: true,
    data: "email-session",
  }));
  form.switchChannel("email");
  form.email = "  reader@example.test  ";
  await Promise.all([form.sendCode(), form.sendCode()]);
  form.code = "001234";
  await Promise.all([form.submit(), form.submit()]);
  assert.deepEqual(requests, [
    {
      url: "/api/user/email/code",
      method: "POST",
      body: { email: "reader@example.test", purpose: "LOGIN" },
      token: undefined,
    },
    {
      url: "/api/user/email/login",
      method: "POST",
      body: { email: "reader@example.test", code: "001234" },
      token: undefined,
    },
  ]);
  assert.equal(form.code, "");
  assert.deepEqual(events, [["logged-in", "email-session"]]);
});

test("绑定码与登录码分开，绑定携带当前令牌，成功后不替换会话", async (t) => {
  const { form, requests, events } = fixture(t, true);
  form.email = "owner@example.test";
  await form.sendCode();
  form.code = "001234";
  await form.submit();
  assert.equal(requests[0].url, "/api/user/email/code");
  assert.deepEqual(requests[0].body, { email: form.email, purpose: "BIND" });
  assert.equal(requests[1].url, "/api/user/email/bind");
  assert.deepEqual(requests[1].body, { email: form.email, code: "001234" });
  assert.ok(requests.every((request) => request.token === "current-session"));
  assert.deepEqual(events, [["bound"]]);
});

test("无效输入不会发送请求，投递失败不启动倒计时，绑定失败不显示已绑定", async (t) => {
  const { form, requests, events } = fixture(t, true, () => ({
    success: false,
    errorMsg: "暂时无法处理，请稍后重试",
  }));
  form.email = "invalid";
  await form.sendCode();
  assert.match(form.error, /邮箱/);
  form.email = "owner@example.test";
  form.code = "abcd";
  await form.submit();
  assert.equal(requests.length, 0);
  await form.sendCode();
  assert.match(form.error, /稍后重试/);
  assert.equal(form.countdown, 0);
  assert.equal(form.busy, false);
  form.code = "001234";
  await form.submit();
  assert.match(form.error, /稍后重试/);
  assert.equal(form.code, "");
  assert.deepEqual(events, []);
});
