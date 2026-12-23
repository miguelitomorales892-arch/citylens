package com.citylens.agent;

import java.util.List;
import java.util.Optional;

/** 只读找店建议。调用方先按业务权限筛选候选门店，渲染时将回答当作纯文本。 */
public interface CityLensAgent {

  /** 编号按字符串传递。只允许发送公开的门店名称和商圈。 */
  record Shop(String id, String name, String area) {}

  /** 返回的 ID 必须来自同一次请求的候选集。 */
  record Reply(String answer, List<String> shopIds) {
    public Reply {
      shopIds = List.copyOf(shopIds);
    }

    @Override
    public String toString() {
      return "Reply[shops=" + shopIds.size() + "]";
    }
  }

  /** 需要当前请求的登录身份。联调服务不可用时返回空，调用方仍可展示原有门店列表。 */
  Optional<Reply> ask(String question, List<Shop> shops);
}
