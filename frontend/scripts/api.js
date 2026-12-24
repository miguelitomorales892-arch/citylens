export class ApiError extends Error {
  constructor(message, status = 0) {
    super(message);
    this.name = "ApiError";
    this.status = status;
  }
}

// Java Long order IDs must survive parsing without JavaScript precision loss.
export function parseResponseText(text) {
  const lossless = text.replace(
    /"(?:\\.|[^"\\])*"|-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?/g,
    (token) =>
      /^-?\d{16,}$/.test(token) && !Number.isSafeInteger(Number(token))
        ? JSON.stringify(token)
        : token,
  );
  return JSON.parse(lossless);
}

export function safeReturn(value, origin) {
  try {
    const target = new URL(value || "/", origin);
    return target.origin === origin && !target.pathname.startsWith("/login")
      ? target.pathname + target.search + target.hash
      : "/";
  } catch {
    return "/";
  }
}

export function imagePath(value) {
  const path = String(value || "").trim();
  if (/^https?:\/\//i.test(path)) {
    return path;
  }
  if (/^\/(imgs|assets)\//.test(path) && !path.includes("..")) {
    return path;
  }
  if (/^\/blogs\//.test(path) && !path.includes("..")) {
    return "/imgs" + path;
  }
  return "/assets/image-placeholder.svg";
}

export function images(value) {
  return String(value || "")
    .split(",")
    .filter((path) => path.trim())
    .map(imagePath);
}

export function money(cents) {
  if (cents == null || cents === "" || !Number.isFinite(Number(cents))) {
    return "—";
  }
  return (Number(cents) / 100).toFixed(2).replace(/\.00$/, "");
}

export function createApi({
  fetchImpl = fetch,
  tokenProvider,
  onUnauthorized,
  timeout = 10000,
}) {
  return async function request(
    path,
    { method = "GET", params, body, quiet = false, signal, readEvents, timeoutMs = timeout } = {},
  ) {
    const query = new URLSearchParams();
    Object.entries(params || {}).forEach(([key, value]) => {
      if (value != null && value !== "") {
        query.set(key, String(value));
      }
    });
    const url = "/api" + path + (query.size ? "?" + query.toString() : "");
    // 原生 EventSource 不能设置本项目所需的 authorization 请求头。用同一个
    // fetch 封装承载普通请求和 SSE，登录令牌只放在请求头，避免出现在 URL 中。
    const headers = { Accept: readEvents ? "text/event-stream" : "application/json" };
    const token = tokenProvider();
    // 请求发出后可能已经换号。旧身份的成功回包和 401 均不能交给新会话。
    function checkSession() {
      if (token !== tokenProvider()) throw new ApiError("登录身份已变更，请刷新页面", 403);
    }
    if (token) {
      headers.authorization = token;
    }
    const multipart =
      typeof FormData !== "undefined" && body instanceof FormData;
    if (body != null && !multipart) {
      headers["Content-Type"] = "application/json";
    }
    const controller = new AbortController();
    // 页面离开时主动取消正在进行的请求，超时只中止本次传输，保留后续补查机会。
    // finally 移除外部监听，避免多次重连在同一个页面信号上积累回调。
    const cancel = () => controller.abort();
    if (signal?.aborted) cancel();
    else signal?.addEventListener("abort", cancel, { once: true });
    const timer = setTimeout(cancel, timeoutMs);
    try {
      const response = await fetchImpl(url, {
        method,
        headers,
        credentials: "same-origin",
        // 实时查询与断线补查都需要最新状态，常规请求沿用浏览器默认缓存策略。
        cache: readEvents || signal ? "no-store" : "default",
        signal: controller.signal,
        body:
          body == null ? undefined : multipart ? body : JSON.stringify(body),
      });
      checkSession();
      if (response.status === 401) {
        if (!controller.signal.aborted) onUnauthorized(quiet);
        throw new ApiError("登录已过期，请重新登录", 401);
      }
      if (response.status === 503 && response.headers.get("X-CityLens-Auth") === "unavailable") {
        // 错误正文、凭据和请求地址都不回显。发码、登录等写请求可能已生效，不能自动重发。
        const id = response.headers.get("X-CityLens-Event");
        const reference = id !== token && /^[a-f0-9]{32}$/.test(id) ? " 事件编号 " + id : "";
        const notice = method === "GET" ? "请稍后再试。" : "请先核对操作结果，勿重复提交。";
        const error = new ApiError("登录服务暂时不可用，" + notice + reference, 503);
        error.authUnavailable = true;
        throw error;
      }
      if (!response.ok) {
        throw new ApiError(
          response.status === 429
            ? "操作太频繁，请稍后再试"
            : "服务暂时不可用，请稍后重试",
          response.status,
        );
      }
      if (readEvents) {
        // SSE 是持续返回的分帧数据，不能像普通 JSON 一样等到连接结束再解析。
        // 必须等待读取完成才清理计时器，才能处理已连上但一直没有事件的情况。
        if (!response.body || !response.headers.get("content-type")?.startsWith("text/event-stream")) {
          throw new ApiError("实时通知暂时不可用", 503);
        }
        return await readEvents(response.body);
      }
      const result = parseResponseText(await response.text());
      checkSession();
      if (!result.success) {
        throw new ApiError(
          result.errorMsg || "操作未完成，请重试",
          response.status,
        );
      }
      return result;
    } catch (error) {
      if (error instanceof ApiError) {
        throw error;
      }
      throw new ApiError(
        error.name === "AbortError"
          ? "请求超时，请稍后重试"
          : "网络连接失败，请检查连接",
      );
    } finally {
      clearTimeout(timer);
      signal?.removeEventListener("abort", cancel);
    }
  };
}
