import { readServerEvents, waitForRetry } from "./server-events.js";

// 每个页面维护自己已确认的消息编号。不能在多个标签页间共用一个“最大值”，
// 否则先收到推送的页面会让另一页在断线恢复时跳过尚未收到的消息。
export async function followInbox({
  api, signal, after = null, active = () => true, onCursor, onReady, onMessage,
  streamTimeout = 70000, retryMs = 1000,
}) {
  let cursor = after == null ? null : String(after);
  let retries = 0;
  const running = () => !signal.aborted && active();
  while (running()) {
    let ready = false;
    const accept = (event, id, data) => {
      if (!running()) return true;
      // 空收件箱的起点是 0，和首次连接不带 after 的含义不同。仅接受规范十进制游标。
      if (!/^(0|[1-9]\d{0,18})$/.test(id) || BigInt(id) > 9223372036854775807n) {
        throw new Error("消息编号无效");
      }
      if (event === "ready") {
        // 断线续读时服务端应回显上次游标。不得用新的最大编号越过漏收的消息。
        if (cursor !== null && cursor !== id) throw new Error("消息起点不一致");
        if (cursor === null) {
          cursor = id;
          onCursor(id);
        }
        ready = true;
        if (Number.isSafeInteger(data?.unread) && data.unread >= 0) onReady(data.unread);
        return false;
      }
      if (!ready || id === "0" || String(data?.id) !== id ||
          (typeof data.id === "number" && !Number.isSafeInteger(data.id))) {
        throw new Error("消息内容与编号不一致");
      }
      // 服务端按编号升序补发。消息 id 是 Java Long，不能转 Number 比较相邻的长编号。
      if (BigInt(id) <= BigInt(cursor)) return false;
      onMessage(data);
      cursor = id;
      onCursor(id);
      retries = 0;
      return false;
    };
    try {
      // 首次订阅由服务器选定起始位置。后续正常结束或网络中断都从已完整处理的最后一条续读。
      // 服务端连接约 60 秒结束，客户端留出网络缓冲时间，鉴权始终走 createApi 请求头。
      await api("/inbox/events", {
        params: cursor === null ? undefined : { after: cursor },
        signal, timeoutMs: streamTimeout, quiet: true,
        readEvents: (body) => readServerEvents(body, ["ready", "inbox"], accept),
      });
      if (ready) retries = 0;
    } catch (error) {
      // 登录过期、访问被拒绝或接口不支持时停止，避免无权连接持续重试。
      if ([400, 401, 403, 404].includes(error.status)) return;
    }
    if (!running()) return;
    await waitForRetry(Math.min(retryMs * 2 ** Math.min(retries++, 5), 20000), signal);
  }
}
