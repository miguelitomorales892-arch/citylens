package com.citylens.reliability;

import cn.hutool.json.JSONUtil;
import com.citylens.auth.AdminPolicy;
import com.citylens.dto.Result;
import com.citylens.service.IOperationAuditService;
import com.citylens.utils.RefreshTokenInterceptor;
import com.citylens.utils.UserHolder;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

// Boot 4 使用 jakarta.annotation.Resource 注入 IOperationAuditService，保留原有按名称优先的装配规则。
// Spring MVC 7 拦截器接收 Jakarta Servlet 请求与响应，继续使用 javax 类型将无法覆盖原回调。
@Component
public class AccessGuard implements HandlerInterceptor {
  private static final String AUDIT_ROUTE = AccessGuard.class.getName() + ".auditRoute";

  @Resource
  private IOperationAuditService operationAuditService;

  private final RateLimiter limits;
  private final AdminPolicy admins;

  @Value("${citylens.monitor-token:}")
  private String monitorToken;

  public AccessGuard(RateLimiter limits, AdminPolicy admins) {
    this.limits = limits;
    this.admins = admins;
  }

  private static boolean under(String path, String prefix) {
    return path.equals(prefix) || path.startsWith(prefix + "/");
  }

  private static boolean requiresAdmin(String path, boolean read) {
    return under(path, "/admin")
        || under(path, "/ops")
        || (!read && (under(path, "/shop") || under(path, "/voucher")));
  }

  @Override
  public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler)
      throws Exception {
    // 已鉴权长连接的完成分派没有新的业务操作，不能二次鉴权、扣减配额或重写已发送的响应。
    if (RefreshTokenInterceptor.isStreamCompletion(req)) {
      return true;
    }
    // 以 MVC 已选中的路由模板鉴权，避免上下文前缀或路径参数导致原始 URI 和控制器不一致。
    Object pattern = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    String path =
        pattern != null && !"/**".equals(pattern.toString())
            ? pattern.toString()
            : req.getRequestURI().substring(req.getContextPath().length());
    String method = req.getMethod();
    boolean read = "GET".equals(method) || "HEAD".equals(method);
    if (requiresAdmin(path, read)) {
      res.setHeader("Cache-Control", "no-store");
      if (UserHolder.getUser() == null) {
        return reject(res, 401, "请先登录");
      }
      if (!admins.currentUserIsAdmin()) {
        return reject(res, 403, "当前账号没有管理权限");
      }
      // 只记固定路由，避免把请求参数、原始业务编号或个人填写的信息写入审计。
      if (!read && pattern != null && !"/**".equals(pattern.toString())) {
        req.setAttribute(AUDIT_ROUTE, path);
      }
      return true;
    }
    if (path.equals("/voucher/manage/capabilities")) {
      res.setHeader("Cache-Control", "private, no-store");
    }
    // 支付宝异步通知没有用户令牌。只把这个 POST 交给渠道验签入口，
    // 创建支付和主动查询仍执行原来的登录校验，回调本身也不接受浏览器指定身份。
    if ("POST".equals(method) && path.equals("/voucher-order/pay/sandbox/notify")) {
      return true;
    }
    if (path.equals("/actuator/prometheus")
        && "GET".equals(method)
        && monitorToken != null
        && !monitorToken.isEmpty()) {
      String authorization = req.getHeader("Authorization");
      if (authorization != null
          && MessageDigest.isEqual(
              ("Bearer " + monitorToken).getBytes(StandardCharsets.UTF_8),
              authorization.getBytes(StandardCharsets.UTF_8))) {
        return true;
      }
    }
    boolean experiencePublic =
        (read
                && (path.equals("/experience/capabilities")
                    || path.equals("/experience/cache")
                    || path.equals("/experience/visits")))
            || ("POST".equals(method) && path.equals("/experience/visits"));
    if (path.startsWith("/experience/")
        && !limits.allow("experience-ip:" + req.getRemoteAddr(), 60, 60000)) {
      return reject(res, 429, "体验请求较多，请稍后重试");
    }
    boolean publicRead =
        read
            && (path.startsWith("/shop/")
                || path.startsWith("/shop-type/")
                || path.startsWith("/voucher/")
                || path.equals("/blog/hot")
                || path.equals("/blog/of/shop")
                || path.equals("/blog/search")
                || path.equals("/actuator/health"));
    // 只公开邮箱发码和登录。绑定和查询绑定状态仍须通过令牌校验，发绑定码还要核对用户。
    // 和手机号共用来源限流，防止切换渠道或轮换收件地址绕开每个来源的发送上限。
    boolean login =
        path.equals("/user/code")
            || path.equals("/user/login")
            || path.equals("/user/email/code")
            || path.equals("/user/email/login");
    if (!publicRead && !experiencePublic && !login && UserHolder.getUser() == null) {
      return reject(res, 401, "请先登录");
    }
    if (path.equals("/actuator/prometheus") && !admins.currentUserIsAdmin()) {
      return reject(res, 403, "当前账号没有管理权限");
    }
    if (login && !limits.allowLogin("auth-ip:" + req.getRemoteAddr(), 30, 60000)) {
      return reject(res, 429, "请求过于频繁");
    }
    // 只对发布和回复共用发言额度，避免加载评论和点赞消耗发言次数。
    if (path.equals("/blog-comments")
        && "POST".equals(req.getMethod())
        && !limits.allow("comment-user:" + UserHolder.getUser().getId(), 10, 60000)) {
      return reject(res, 429, "评论过于频繁，请稍后再试");
    }
    if (path.startsWith("/voucher-order/seckill/") && !read) {
      if (!limits.allow("claim-user:" + UserHolder.getUser().getId(), 10, 1000)
          || !limits.allow("claim-global", 1000, 1000)) {
        return reject(res, 429, "抢购繁忙，请稍后重试");
      }
    }
    if (read
        && path.startsWith("/voucher-order/")
        && !limits.allow("order-read:" + UserHolder.getUser().getId(), 30, 1000)) {
      return reject(res, 429, "查询过于频繁");
    }
    return true;
  }

  private boolean reject(HttpServletResponse res, int status, String text) throws Exception {
    res.setStatus(status);
    res.setContentType("application/json;charset=UTF-8");
    res.getWriter().write(JSONUtil.toJsonStr(Result.fail(text)));
    return false;
  }

  @Override
  public void afterCompletion(
      HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
    if (!(req.getAttribute(AUDIT_ROUTE) instanceof String path)) {
      return;
    }
    operationAuditService.recordAudit(
        UserHolder.getUser() == null ? null : UserHolder.getUser().getId(),
        req.getMethod(),
        path,
        res.getStatus());
  }
}
