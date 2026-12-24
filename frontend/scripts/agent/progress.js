import { readServerEvents } from "../server-events.js";

const terminal = new Set(["DONE", "DEGRADED", "INVALIDATED"]);

// 只有固定阶段和本次检索范围内的数量可以显示。候选数量不代表最终命中数。
function description({ stage, count }) {
  if (stage === "PLANNING") return "正在识别找店条件…";
  if (stage === "SEARCHING") return "正在筛选门店…";
  if (count != null && (!Number.isInteger(count) || count < 0 || count > 20)) return "";
  if (stage === "CANDIDATES" && count != null) return "找到 " + count + " 家候选门店，等待核对…";
  const scope = count == null ? "" : " " + count + " 家候选门店的";
  if (stage === "CHECKING_VOUCHERS") return "正在核对" + scope + "优惠券…";
  if (stage === "CHECKING_NOTES") return "正在核对" + scope + "笔记…";
  return "";
}

// 一个 POST 最多订阅一次。流的超时、断线、拒绝和终态都不能取消提交或触发补查。
export function watchProgress(api, id, signal, active, show) {
  const stream = new AbortController();
  const delay = setTimeout(subscribe, 1000);
  const deadline = setTimeout(stop, 8000);
  let sequence = 0;
  signal.addEventListener("abort", stop, { once: true });

  function stop() {
    if (stream.signal.aborted) return;
    clearTimeout(delay);
    clearTimeout(deadline);
    signal.removeEventListener("abort", stop);
    stream.abort();
    if (active()) show("");
  }

  function accept(event, eventId, data) {
    if (stream.signal.aborted || !active() || data?.clientTurnId !== id) return true;
    if (!Number.isSafeInteger(data.sequence) || (eventId && eventId !== String(data.sequence))) return true;
    if (data.sequence <= sequence) return false;
    sequence = data.sequence;
    if (terminal.has(data.stage)) return true;
    const text = description(data);
    if (text) show(text);
    return false;
  }

  async function subscribe() {
    try {
      if (stream.signal.aborted || !active()) return;
      await api("/agent/turns/" + id + "/events", {
        signal: stream.signal, quiet: true,
        readEvents: body => readServerEvents(body, ["progress"], accept),
      });
    } catch {
      // 旧版、限额已满或切换实例时仍等待原 POST 的完整答复。
    } finally {
      stop();
    }
  }
  return stop;
}
