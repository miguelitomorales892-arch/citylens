import { readServerEvents, waitForRetry } from "./server-events.js";

// 这里描述的是秒杀请求的履约进度。支付、关单和核销属于订单自己的状态，
// 不能把收到 SUCCESS 事件当作扣款、付款或核销凭证。
export const reservationMessages = {
  PROCESSING: "抢购请求已受理，正在确认结果，请勿重复提交。",
  SUCCESS: "订单已生成，请在订单列表中查看付款和使用状态。",
  FAILED: "本次抢购未成功，请返回店铺查看。",
  REVIEW: "本次请求正在等待人工核对，请勿重复提交。",
};

function finished(status) {
  return status?.state === "SUCCESS" || status?.state === "FAILED";
}

export function isNewReservation(id, current, next) {
  // Java Long 可能超过 JS 精确整数范围。路径参数始终保留原始十进制字符串，
  // 普通查询与 SSE 均使用 parseResponseText 保护长整型，再逐位比对订单号。
  if (!next || String(next.order_id) !== id || finished(current)) return false;
  if (typeof next.order_id === "number" && !Number.isSafeInteger(next.order_id)) return false;
  // 第一个合法版本就是 0，不能用真值判断。旧版和重复推送不应刷新列表或回退页面。
  return Object.hasOwn(reservationMessages, next.state) &&
    Number.isSafeInteger(next.version) && next.version >= 0 &&
    (!current || next.version > current.version);
}

// 与站内消息共用 SSE 分帧，订单进度只消费 reservation，版本仍从订单快照读取。
export function readReservationEvents(body, accept) {
  return readServerEvents(body, ["reservation"], (event, id, data) => accept(data));
}

export async function followReservation({
  id, api, signal, initial, onChange, onError,
  streamTimeout = 25000, retryMs = 5000, active = () => true,
}) {
  if (!/^[1-9]\d{0,18}$/.test(id)) return;
  const path = "/voucher-order/requests/" + id;
  // 刷新复用已显示的版本时也先核对订单号，不能让上一笔订单的终态阻止新订阅。
  let current = isNewReservation(id, null, initial) ? initial : null;
  let retries = 0;
  const running = () => !signal.aborted && active();
  function accept(next) {
    if (!running()) return true;
    if (isNewReservation(id, current, next)) {
      current = next;
      retries = 0;
      onChange(next);
    }
    // REVIEW 等待人工处理，可能出现更高版本的重试或最终结果，继续接收通知。
    return finished(current);
  }

  while (running()) {
    let subscribed = false;
    try {
      // 页面首次打开、连接被服务端关闭、网络中断或长时间未返回时均先补查。
      // 查询只读本人请求状态，绝不自动重复发起抢购。
      const snapshot = await api(path, { signal });
      accept(snapshot.data);
      if (!running() || finished(current)) return;
      if (!current) {
        onError("暂时无法确认本次请求，请刷新订单。");
        return;
      }
      if (retries) {
        // 订阅服务繁忙时不立刻反复建连。先读到最新状态，再逐步增加等待时间。
        await waitForRetry(Math.min(retryMs * retries, 20000), signal);
        if (!running()) return;
      }
      subscribed = true;
      await api(path + "/events", {
        signal,
        timeoutMs: streamTimeout,
        readEvents: (body) => readReservationEvents(body, accept),
      });
      if (finished(current)) return;
      retries++;
    } catch (error) {
      if (!running()) return;
      // 本人查询被拒绝或登录失效时终止，避免重连反复访问无权查看的订单。
      if (error.status === 200 || [400, 401, 403, 404].includes(error.status)) {
        onError(error.message);
        return;
      }
      retries++;
      // 鉴权通道暂时不可用时，立即补查也会再次访问同一通道。只退避后读取状态。
      if (!subscribed || error.status === 429 || error.authUnavailable) {
        if (!current) onError(error.authUnavailable ? error.message : "暂时无法连接，正在重新确认抢购结果。");
        await waitForRetry(Math.min(retryMs * retries, 20000), signal);
      }
    }
  }
}
