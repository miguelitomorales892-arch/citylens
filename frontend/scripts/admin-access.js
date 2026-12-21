// 导航仅提示可用功能。进入页面和每次业务请求均由服务端重新鉴权。
export async function showAdminLink(api, signal) {
  try {
    const { data } = await api("/voucher/manage/capabilities", { quiet: true, signal });
    return !signal.aborted && data?.can_create_voucher === true;
  } catch {
    return false;
  }
}

export function id(value) {
  return typeof value === "string" && /^[1-9]\d{0,18}$/.test(value) &&
    (value.length < 19 || value <= "9223372036854775807") ? value : "";
}

export async function adminSession(api, signal) {
  const { data } = await api("/admin/session", { quiet: true, signal });
  return !signal.aborted && data?.admin === true ? id(data.userId) : "";
}
