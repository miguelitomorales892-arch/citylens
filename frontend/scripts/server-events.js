import { parseResponseText } from "./api.js";

// fetch 的一次 read 可能只包含半个汉字、半条消息，也可能含多条消息。
// 保留跨块的 UTF-8 解码状态和末尾残片，遇到 SSE 空行后再解析完整事件。
export async function readServerEvents(body, allowedEvents, accept) {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let pending = "";
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) return;
      pending += decoder.decode(value, { stream: true });
      // CRLF 可能拆在相邻两个数据块中。块末单独的 CR 暂存到下一次读取。
      const blocks = pending.replace(/\r\n/g, "\n").replace(/\r(?!$)/g, "\n").split("\n\n");
      pending = blocks.pop();
      if (pending.length > 65536) throw new Error("事件过长，请重新连接");
      for (const block of blocks) {
        let event = "";
        let id = "";
        const data = [];
        for (const line of block.split("\n")) {
          if (line.startsWith("id:")) id = line.slice(3).trim();
          if (line.startsWith("event:")) event = line.slice(6).trim();
          if (line.startsWith("data:")) data.push(line.slice(5).replace(/^ /, ""));
        }
        // 心跳为注释，不解析成业务数据。只有调用方订阅的事件才解码为 JSON。
        // SSE 的 id 保留十进制原文，data 中的 Java Long 则经过项目统一的无损解析。
        if (allowedEvents.includes(event) && data.length &&
            accept(event, id, parseResponseText(data.join("\n")))) {
          return;
        }
      }
    }
  } finally {
    // 收到最终状态时主动结束读取，网络已断开时 cancel 也可能返回拒绝。
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}

export function waitForRetry(ms, signal) {
  // 页面跳转后立即清掉退避计时器，防止旧页面带着新的会话令牌再次发起请求。
  return new Promise((resolve) => {
    const timer = setTimeout(finish, ms);
    function finish() {
      clearTimeout(timer);
      signal.removeEventListener("abort", finish);
      resolve();
    }
    if (signal.aborted) finish();
    else signal.addEventListener("abort", finish, { once: true });
  });
}
