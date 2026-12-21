package com.citylens.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 所有读写均以当前收件人为边界，消息编号单独使用不能证明归属。 */
public interface InboxMapper {

  /** 必须与 send 处于同一个事务，已有锁行即使值未改变，也会被锁定到本次事务结束。 */
  int serialize(@Param("recipient") long recipient);

  /** 同事件、同收件人、同类型只落一次库。重复投递不覆盖首次发送时间和已读状态。 */
  int send(
      @Param("kind") String kind,
      @Param("event") String event,
      @Param("recipient") long recipient,
      @Param("actor") long actor,
      @Param("target") long target,
      @Param("source") long source);

  /** 首次连接只订阅此刻之后的消息，已存在的历史由列表分页加载。 */
  long latest(@Param("recipient") long recipient);

  long unread(@Param("recipient") long recipient);

  /** 只有本人名下的未读消息能更新，重复请求保留第一次阅读时间。 */
  int read(@Param("recipient") long recipient, @Param("id") long id);

  /** 已读更新没有命中时，区分本人重复阅读和无权访问，不能直接把两者都当作成功。 */
  int owned(@Param("recipient") long recipient, @Param("id") long id);

  /** before 为正时向旧消息翻页，否则从 after 之后按编号顺序补读新消息。 */
  List<Map<String, Object>> page(
      @Param("recipient") long recipient,
      @Param("kind") String kind,
      @Param("before") long before,
      @Param("after") long after);
}
