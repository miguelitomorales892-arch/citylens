import { id } from "./admin-access.js";

export const sections = [
  { page: "shops", group: "门店业务", title: "门店维护", icon: "office-building", hint: "查找门店，维护地址、营业时间和店铺封面。" },
  { page: "vouchers", group: "门店业务", title: "优惠券管理", icon: "tickets", hint: "选择发券门店，查看在售券或新建普通券和限时券。" },
  { page: "analytics", group: "运营管理", title: "经营分析", icon: "data-analysis", hint: "按日期查看访客、互动和订单转化。" },
  { page: "inventory", group: "运营管理", title: "抢购与库存", icon: "box", hint: "核对限时券库存，处理待复核的抢购申请。" },
  { page: "events", group: "系统维护", title: "消息投递", icon: "message", hint: "查看未完成的业务与统计事件，重试待复核的投递。" },
  { page: "consistency", group: "系统维护", title: "数据核对", icon: "finished", hint: "分批核对互动与消息数据，确认差异后再修复。" },
];

export function sectionHash({ page, shopId, voucherId }) {
  if (!sections.some((item) => item.page === page)) return "#shops";
  const q = new URLSearchParams();
  if (["vouchers", "shops", "analytics"].includes(page) && id(shopId)) q.set("shopId", shopId);
  if (page === "inventory" && id(voucherId)) q.set("voucherId", voucherId);
  return "#" + page + (q.size ? "?" + q : "");
}

export function parseSection(hash) {
  const [page, query] = hash.slice(1).split("?");
  const section = sections.find((item) => item.page === page) || sections[0];
  const params = new URLSearchParams(query);
  return { section, shopId: id(params.get("shopId")), voucherId: id(params.get("voucherId")) };
}
