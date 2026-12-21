import test from "node:test";
import assert from "node:assert/strict";
import { adminSession, id, showAdminLink } from "../scripts/admin-access.js";
import { parseSection, sectionHash } from "../scripts/admin-routes.js";

test("导航只接受服务端明确授予的权限，空响应、异常和取消均隐藏", async () => {
  const controller = new AbortController();
  const signal = controller.signal;
  const allowed = async (path, options) => {
    assert.equal(path, "/voucher/manage/capabilities");
    assert.equal(options.signal, signal);
    assert.equal(options.quiet, true);
    return { data: { can_create_voucher: true } };
  };
  assert.equal(await showAdminLink(allowed, signal), true);
  for (const data of [undefined, {}, { admin: true }, { can_create_voucher: "true" },
    { can_create_voucher: false }, { can_create_voucher: 1 }]) {
    assert.equal(await showAdminLink(async () => ({ data }), signal), false);
  }
  assert.equal(await showAdminLink(async () => { throw Error("offline"); }, signal), false);
  const pending = showAdminLink(allowed, signal);
  controller.abort();
  assert.equal(await pending, false);
});

test("进入后台须单独校验会话，导航标志、伪布尔值和过期响应无效", async () => {
  const controller = new AbortController();
  const signal = controller.signal;
  const userId = "9007199254740993";
  const session = async (path, options) => {
    assert.equal(path, "/admin/session");
    assert.equal(options.signal, signal);
    return { data: { admin: true, userId } };
  };
  assert.equal(await adminSession(session, signal), userId);
  for (const data of [null, { userId, can_create_voucher: true }, { admin: true },
    { admin: "true", userId }, { admin: true, userId: 3 }, { admin: true, userId: "0" }]) {
    assert.equal(await adminSession(async () => ({ data }), signal), "");
  }
  await assert.rejects(adminSession(async () => { throw Error("403"); }, signal), /403/);
  const pending = adminSession(session, signal);
  controller.abort();
  assert.equal(await pending, "");
});

test("后台路由保留完整的正整数编号，过滤越界值和无关参数", () => {
  const shopId = "9223372036854775807";
  assert.equal(id(shopId), shopId);
  for (const value of [0, 1, null, "0", "-2", "01", "1e3", " 7", "9223372036854775808"]) {
    assert.equal(id(value), "");
  }
  const hash = sectionHash({ page: "vouchers", shopId, voucherId: "3", action: "publish" });
  assert.equal(hash, "#vouchers?shopId=" + shopId);
  assert.equal(parseSection(hash).shopId, shopId);
  assert.equal(parseSection("#inventory?voucherId=1%2Ffail").voucherId, "");
  assert.equal(parseSection("#/ops/seckill/requests/2/fail").section.page, "shops");
  assert.equal(sectionHash({ page: "events", shopId }), "#events");
  assert.equal(sectionHash({ page: "publish" }), "#shops");
});
