package com.citylens.auth;

import com.citylens.dto.UserDTO;
import com.citylens.utils.UserHolder;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 管理员只由部署配置指定。店员授权、昵称、客户端参数和界面状态都不能授予后台权限。 */
@Component
public final class AdminPolicy {
  private final Set<String> ids;

  public AdminPolicy(@Value("${citylens.catalog-admin-ids:}") String configured) {
    ids =
        Arrays.stream(configured.split(","))
            .map(String::trim)
            .filter(AdminPolicy::validId)
            .collect(Collectors.toUnmodifiableSet());
  }

  private static boolean validId(String id) {
    return id.matches("[1-9][0-9]{0,18}")
        && (id.length() < 19 || id.compareTo(Long.toString(Long.MAX_VALUE)) <= 0);
  }

  public boolean enabled() {
    return !ids.isEmpty();
  }

  public boolean contains(String id) {
    return id != null && ids.contains(id);
  }

  public boolean currentUserIsAdmin() {
    UserDTO user = UserHolder.getUser();
    return user != null && user.getId() != null && contains(user.getId().toString());
  }
}
