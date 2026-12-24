package com.citylens.agent.notes;

import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 原站笔记只读。授权只绑定本人当时看过的门店和正文，点赞、评论不影响版本。 */
@Mapper
interface NotePermissionMapper {
  record Entry(
      long id,
      long shop,
      String title,
      String text,
      String digest,
      String version,
      boolean approved,
      boolean current) {
    @Override
    public String toString() {
      return "Entry[redacted]";
    }
  }

  String OWN =
      """
      SELECT b.id,b.shop_id,b.title,b.content,SHA2(b.content,256),
        SHA2(CONCAT_WS(':',b.id,b.user_id,b.shop_id,SHA2(b.title,256),SHA2(b.content,256),
          COALESCE(s.content_version,0),COALESCE(s.visibility_version,0)),256),
        COALESCE(s.approved=1 AND s.visible=1 AND s.withdrawn=0,0),
        COALESCE(s.shop_id=b.shop_id AND s.content_sha=SHA2(b.content,256),0)
      FROM tb_blog b LEFT JOIN cl_agent_note_source s ON s.note_id=b.id
      WHERE b.user_id=#{author}
        AND (s.note_id IS NULL OR (s.synthetic=0 AND s.author_id=b.user_id))
      """;

  @Select(OWN + " AND b.id<#{before} ORDER BY b.id DESC LIMIT 9")
  @Options(timeout = 2)
  List<Entry> page(@Param("author") long author, @Param("before") long before);

  @Select(OWN + " AND b.id=#{id}")
  @Options(timeout = 2)
  Entry own(@Param("author") long author, @Param("id") long id);

  // 与同步任务在同一专用行串行，暂停同步时也允许撤回。不对业务表加写锁。
  @Select("SELECT id FROM cl_agent_note_control WHERE id=1 FOR UPDATE")
  @Options(timeout = 2)
  Integer lockControl();

  @Insert(
      """
      INSERT INTO cl_agent_note_source
        (note_id,shop_id,author_id,content_sha,content_version,visibility_version,
         synthetic,approved,visible,withdrawn)
      VALUES (#{n.id},#{n.shop},#{author},#{n.digest},1,1,0,1,1,0)
      ON DUPLICATE KEY UPDATE
        content_version=content_version+IF(content_sha=#{n.digest} AND shop_id=#{n.shop},0,1),
        visibility_version=visibility_version+1,shop_id=#{n.shop},content_sha=#{n.digest},
        approved=1,visible=1,withdrawn=0
      """)
  int grant(@Param("author") long author, @Param("n") Entry note);

  @Update(
      """
      UPDATE cl_agent_note_source
      SET approved=0,visible=0,withdrawn=1,visibility_version=visibility_version+1
      WHERE note_id=#{id} AND author_id=#{author} AND synthetic=0
      """)
  int revoke(@Param("author") long author, @Param("id") long id);
}
