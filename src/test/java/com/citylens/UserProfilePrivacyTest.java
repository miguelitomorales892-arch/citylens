package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.citylens.entity.UserInfo;
import com.citylens.mapper.UserInfoMapper;
import com.citylens.service.impl.UserInfoServiceImpl;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

class UserProfilePrivacyTest {
  private final UserInfoMapper mapper = mock(UserInfoMapper.class);
  private final UserInfoServiceImpl service = new UserInfoServiceImpl();
  private final JsonMapper json =
      JsonMapper.builder()
          .changeDefaultPropertyInclusion(
              inclusion -> inclusion.withValueInclusion(JsonInclude.Include.NON_NULL))
          .build();

  UserProfilePrivacyTest() {
    ReflectionTestUtils.setField(service, "baseMapper", mapper);
  }

  @Test
  void authorProfileExposesOnlyFieldsUsedByThePage() {
    UserInfo info =
        new UserInfo()
            .setUserId(8L)
            .setCity("成都")
            .setIntroduce("爱喝茶")
            .setGender(true)
            .setBirthday(LocalDate.of(1990, 1, 1))
            .setCredits(15)
            .setLevel(true)
            .setFans(9)
            .setFollowee(2);
    when(mapper.selectById(8L)).thenReturn(info);

    String response = json.writeValueAsString(service.queryUserInfo(8L));
    assertEquals(
        json.readTree(
            """
            {"success":true,"data":{"userId":8,"city":"成都","introduce":"爱喝茶"}}
            """),
        json.readTree(response));
  }

  @Test
  void missingProfileKeepsTheEmptySuccessResponse() {
    String response = json.writeValueAsString(service.queryUserInfo(9L));
    assertEquals(json.readTree("{\"success\":true}"), json.readTree(response));
  }
}
