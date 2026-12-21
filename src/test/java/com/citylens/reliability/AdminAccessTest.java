package com.citylens.reliability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.citylens.auth.AdminPolicy;
import com.citylens.dto.UserDTO;
import com.citylens.service.IOperationAuditService;
import com.citylens.utils.RefreshTokenInterceptor;
import com.citylens.utils.UserHolder;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.HandlerMapping;

class AdminAccessTest {
  private final AccessGuard guard =
      new AccessGuard(mock(RateLimiter.class), new AdminPolicy(" 11, 123 , 11"));

  @AfterEach
  void clear() {
    UserHolder.removeUser();
  }

  private void signIn(long id) {
    UserDTO user = new UserDTO();
    user.setId(id);
    UserHolder.saveUser(user);
  }

  @Test
  void permissionIsClosedByDefaultAndLimitedToExactPositiveIds() throws Exception {
    signIn(11);
    for (String ids : List.of("", " , ", "*,-1,0,011,+11,9223372036854775808")) {
      AdminPolicy policy = new AdminPolicy(ids);
      assertFalse(policy.enabled());
      AccessGuard closed = new AccessGuard(mock(RateLimiter.class), policy);
      MockHttpServletResponse response = new MockHttpServletResponse();
      assertFalse(
          closed.preHandle(
              new MockHttpServletRequest("GET", "/admin/session"), response, new Object()));
      assertEquals(403, response.getStatus());
    }
    AdminPolicy policy = new AdminPolicy("111, 22 , " + Long.MAX_VALUE);
    assertFalse(policy.currentUserIsAdmin());
    signIn(Long.MAX_VALUE);
    assertTrue(policy.currentUserIsAdmin());
  }

  @Test
  void adminChecksRunBeforeControllerArgumentBindingForEveryManagementRoute() throws Exception {
    for (String route :
        List.of(
            "GET /admin/session",
            "HEAD /admin/session",
            "POST /shop",
            "PUT /shop",
            "POST /voucher",
            "POST /voucher/seckill",
            "GET /ops/activity",
            "GET /ops/visitors",
            "GET /ops/consistency",
            "POST /ops/consistency",
            "GET /ops/seckill/tasks",
            "GET /ops/seckill/dead-letters",
            "GET /ops/outbox",
            "POST /ops/outbox/{id}/retry",
            "GET /ops/messages/failures",
            "GET /ops/analytics/outbox",
            "GET /ops/analytics/failures",
            "POST /ops/analytics/outbox/{eventId}/retry",
            "GET /ops/seckill/{id}/reconcile",
            "POST /ops/seckill/{id}/publish",
            "POST /ops/seckill/{id}/recover",
            "POST /ops/seckill/requests/{id}/retry",
            "POST /ops/seckill/requests/{id}/fail")) {
      String[] parts = route.split(" ");
      MockHttpServletRequest request = new MockHttpServletRequest(parts[0], "/app/route");
      request.setContextPath("/app");
      request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, parts[1]);
      UserHolder.removeUser();
      assertStatus(request, 401);
      signIn(12);
      assertStatus(request, 403);
      signIn(123);
      assertStatus(request, 200);
    }
  }

  private void assertStatus(MockHttpServletRequest request, int status) throws Exception {
    MockHttpServletResponse response = new MockHttpServletResponse();
    assertEquals(status == 200, guard.preHandle(request, response, new Object()));
    assertEquals(status, response.getStatus());
    assertEquals("no-store", response.getHeader("Cache-Control"));
  }

  @Test
  void onlyAuthorizedWritesAuditTheMatchedTemplateWithoutPrivateInput() throws Exception {
    IOperationAuditService audit = mock(IOperationAuditService.class);
    ReflectionTestUtils.setField(guard, "operationAuditService", audit);
    signIn(11);
    for (String route :
        List.of("/shop", "/voucher", "/voucher/seckill", "/ops/analytics/outbox/{eventId}/retry")) {
      String path = route.replace("{eventId}", "private-value");
      MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
      request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, route);
      request.addParameter("name", "private-value");
      MockHttpServletResponse response = new MockHttpServletResponse();
      assertTrue(guard.preHandle(request, response, new Object()));
      guard.afterCompletion(request, response, new Object(), null);
      verify(audit).recordAudit(11L, "POST", route, 200);
    }
    MockHttpServletRequest read = new MockHttpServletRequest("GET", "/ops/activity");
    read.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/ops/activity");
    assertStatus(read, 200);
    guard.afterCompletion(read, new MockHttpServletResponse(), new Object(), null);
    verifyNoMoreInteractions(audit);
  }

  @Test
  void anonymousRequestCannotReuseTheThreadsPreviousIdentity() throws Exception {
    signIn(11);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/admin/session");
    new RefreshTokenInterceptor(null)
        .preHandle(request, new MockHttpServletResponse(), new Object());
    assertStatus(request, 401);
  }

  @Test
  void shopDiscoveryAndCustomerOrdersKeepTheirOwnRules() throws Exception {
    assertTrue(
        guard.preHandle(
            new MockHttpServletRequest("GET", "/voucher/list/17"),
            new MockHttpServletResponse(),
            new Object()));
    signIn(12);
    assertTrue(
        guard.preHandle(
            new MockHttpServletRequest("POST", "/voucher-order/ordinary/5"),
            new MockHttpServletResponse(),
            new Object()));
  }
}
