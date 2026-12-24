package com.citylens.reliability;

import static com.citylens.utils.RedisConstants.LOGIN_USER_KEY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.citylens.dto.UserDTO;
import com.citylens.utils.RefreshTokenInterceptor;
import com.citylens.utils.UserHolder;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.OngoingStubbing;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class TokenRefreshTest {
  private static final List<String> KEYS = List.of(LOGIN_USER_KEY + "session");
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final RefreshTokenInterceptor interceptor = new RefreshTokenInterceptor(redis);

  @Test
  void concurrentPersistenceStallDoesNotConsumeBothAttemptsImmediately() throws Exception {
    var other = mock(StringRedisTemplate.class);
    var auth = new RefreshTokenInterceptor(redis, other);
    session().thenThrow(new QueryTimeoutException("both connections waiting on AOF"));
    when(other.execute(script(), eq(KEYS), anyString(), anyString()))
        .thenReturn(List.of("7", "sample", "icon"));
    long start = System.nanoTime();
    assertTrue(refresh(auth));
    assertTrue(System.nanoTime() - start >= 250_000_000L);
    assertEquals(7L, UserHolder.getUser().getId());
    verify(redis).execute(script(), eq(KEYS), anyString(), anyString());
    verify(other).execute(script(), eq(KEYS), anyString(), anyString());
  }

  @Test
  void interruptedRequestDoesNotRereadOrInstallIdentity() throws Exception {
    session()
        .thenAnswer(
            call -> {
              Thread.currentThread().interrupt();
              throw new QueryTimeoutException("cancelled");
            });
    try {
      unavailable(interceptor);
      assertTrue(Thread.currentThread().isInterrupted());
      assertNull(UserHolder.getUser());
      verify(redis).execute(script(), eq(KEYS), anyString(), anyString());
      verifyNoMoreInteractions(redis);
    } finally {
      Thread.interrupted();
    }
  }

  @AfterEach
  void clear() {
    UserHolder.removeUser();
  }

  private static RedisScript<List> script() {
    return any();
  }

  private OngoingStubbing<List> session() {
    return when(redis.execute(script(), eq(KEYS), anyString(), anyString()));
  }

  private boolean refresh() throws Exception {
    return refresh(interceptor);
  }

  private boolean refresh(RefreshTokenInterceptor auth) throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/user/me");
    request.addHeader("Authorization", "session");
    return auth.preHandle(request, new MockHttpServletResponse(), new Object());
  }

  private void unavailable(RefreshTokenInterceptor auth) throws Exception {
    var request = new MockHttpServletRequest("GET", "/user/me");
    request.addHeader("Authorization", "session");
    var response = new MockHttpServletResponse();
    assertFalse(auth.preHandle(request, response, new Object()));
    assertEquals(503, response.getStatus());
    assertEquals("unavailable", response.getHeader("X-CityLens-Auth"));
    assertTrue(response.getHeader("X-CityLens-Event").matches("[0-9a-f]{32}"));
    assertEquals("private, no-store", response.getHeader("Cache-Control"));
    assertTrue(response.getContentAsString().contains("登录服务暂不可用，请稍后再试"));
    assertFalse(response.getContentAsString().contains("session"));
    assertNull(UserHolder.getUser());
  }

  @Test
  void otherConnectionMustRecheckLogoutWithTheSameDeadlineAndExpiry() throws Exception {
    var other = mock(StringRedisTemplate.class);
    var auth = new RefreshTokenInterceptor(redis, other);
    session().thenThrow(new QueryTimeoutException("stalled"));
    when(other.execute(script(), eq(KEYS), anyString(), anyString())).thenReturn(List.of());
    UserHolder.saveUser(new UserDTO());
    assertTrue(refresh(auth));
    assertNull(UserHolder.getUser());
    var deadline = ArgumentCaptor.forClass(String.class);
    var expiry = ArgumentCaptor.forClass(String.class);
    verify(redis).execute(script(), eq(KEYS), deadline.capture(), expiry.capture());
    verify(other).execute(script(), eq(KEYS), eq(deadline.getValue()), eq(expiry.getValue()));
    verifyNoMoreInteractions(redis, other);
  }

  @Test
  void bothConnectionsTimingOutCannotStartAThirdAttempt() throws Exception {
    var other = mock(StringRedisTemplate.class);
    var auth = new RefreshTokenInterceptor(redis, other);
    session().thenThrow(new QueryTimeoutException("stalled"));
    when(other.execute(script(), eq(KEYS), anyString(), anyString()))
        .thenThrow(new QueryTimeoutException("still stalled"));
    unavailable(auth);
    assertNull(UserHolder.getUser());
    verify(redis).execute(script(), eq(KEYS), anyString(), anyString());
    verify(other).execute(script(), eq(KEYS), anyString(), anyString());
    verifyNoMoreInteractions(redis, other);
  }

  @Test
  void otherConnectionIsNotAnEscapeFromLogoutOrAConnectionFailure() throws Exception {
    var other = mock(StringRedisTemplate.class);
    session().thenReturn(List.of()).thenThrow(new RedisConnectionFailureException("offline"));
    assertTrue(refresh(new RefreshTokenInterceptor(redis, other)));
    var auth = new RefreshTokenInterceptor(redis, other);
    unavailable(auth);
    assertNull(UserHolder.getUser());
    verifyNoInteractions(other);
  }

  @Test
  void shortCommandTimeoutReadsTheCurrentIdentityOnceMore() throws Exception {
    session()
        .thenThrow(new QueryTimeoutException("short stall"))
        .thenReturn(List.of("9007199254740993", "昵称", "头像"));
    assertTrue(refresh());
    assertEquals(9007199254740993L, UserHolder.getUser().getId());
    assertEquals("昵称", UserHolder.getUser().getNickName());
    assertEquals("头像", UserHolder.getUser().getIcon());
    var deadline = ArgumentCaptor.forClass(String.class);
    var expiry = ArgumentCaptor.forClass(String.class);
    verify(redis, times(2))
        .execute(script(), eq(KEYS), deadline.capture(), expiry.capture());
    assertEquals(1, deadline.getAllValues().stream().distinct().count());
    assertEquals(1, expiry.getAllValues().stream().distinct().count());
  }

  @Test
  void failedRenewalNeverInstallsAnIdentityOnTheServletThread() throws Exception {
    UserHolder.saveUser(new UserDTO());
    session().thenThrow(new QueryTimeoutException("renewal unavailable"));
    unavailable(interceptor);
    verify(redis, times(2)).execute(script(), eq(KEYS), anyString(), anyString());
    assertNull(UserHolder.getUser());
  }

  @Test
  void logoutBetweenAttemptsCannotAuthorizeThisRequest() throws Exception {
    UserHolder.saveUser(new UserDTO());
    session().thenThrow(new QueryTimeoutException("short stall")).thenReturn(List.of());
    assertTrue(refresh());
    assertNull(UserHolder.getUser());
  }

  @Test
  void disconnectedRedisDoesNotStartAnotherConnection() throws Exception {
    session().thenThrow(new RedisConnectionFailureException("offline"));
    unavailable(interceptor);
    verify(redis).execute(script(), eq(KEYS), anyString(), anyString());
    assertNull(UserHolder.getUser());
  }

  @Test
  void commandErrorsAreNotRetriedOrTreatedAsAnonymous() throws Exception {
    session().thenThrow(new RedisSystemException("bad type", null));
    unavailable(interceptor);
    verify(redis).execute(script(), eq(KEYS), anyString(), anyString());
    assertNull(UserHolder.getUser());
  }

  @Test
  void invalidSessionIsNotRetriedOrAllowedToRetainAnOldUser() throws Exception {
    UserHolder.saveUser(new UserDTO());
    session().thenReturn(List.of());
    assertTrue(refresh());
    verify(redis).execute(script(), eq(KEYS), anyString(), anyString());
    assertNull(UserHolder.getUser());
  }
}
