package com.citylens.agent.notes;

import com.citylens.agent.notes.NoteChange.Source;
import com.citylens.agent.notes.NoteEvents.Event;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 只读业务笔记。写入对象严格限于组合版专用表。 */
@Mapper
public interface NoteMapper {
  String IDS =
      "<foreach collection='ids' item='id' open='(' separator=',' close=')'>" + "#{id}</foreach>";
  String CATALOG =
      "SELECT note_id,shop_id,binding_sha,content_version,visibility_version,"
          + "version,available,event_id,verified,repair_epoch FROM cl_agent_note_catalog";

  record Control(long epoch, int size, Long baseline, long high, long review, boolean revisit) {}

  record Row(
      long id,
      long shop,
      String binding,
      long content,
      long visibility,
      long version,
      boolean available,
      String eventId,
      boolean verified,
      long epoch) {
    NoteChange change() {
      return new NoteChange(id, shop, binding, content, visibility, version, available);
    }

    Event event() {
      return change().event(eventId);
    }
  }

  @Select(
      """
      SELECT repair_epoch,batch_size,baseline,high_id,review_id,review_next
      FROM cl_agent_note_control WHERE id=1 AND running=1 AND budget_ok=1 FOR UPDATE
      """)
  Control control();

  @Select("SELECT repair_epoch FROM cl_agent_note_control WHERE id=1")
  @Options(timeout = 2)
  long epoch();

  @Select("SELECT COALESCE(MAX(note_id),0) FROM cl_agent_note_source")
  long baseline();

  @Select(
      """
      <script>
      SELECT s.note_id,s.shop_id,SHA2(CONCAT_WS(':',s.shop_id,s.author_id,s.content_sha),256),
        s.content_version,s.visibility_version,
        CASE WHEN s.synthetic=#{synthetic} AND s.approved=1 AND s.visible=1 AND s.withdrawn=0
          AND b.user_id=s.author_id AND b.shop_id=s.shop_id AND SHA2(b.content,256)=s.content_sha
        THEN b.content END
      FROM cl_agent_note_source s LEFT JOIN tb_blog b ON s.note_id=b.id
      WHERE s.note_id IN
      """ + IDS + "</script>")
  @Options(timeout = 2)
  List<Source> sources(@Param("ids") List<Long> ids, @Param("synthetic") boolean synthetic);

  @Select({"<script>", CATALOG, "WHERE note_id IN", IDS, "</script>"})
  @Options(timeout = 2)
  List<Row> catalog(@Param("ids") List<Long> ids);

  @Insert(
      """
      INSERT INTO cl_agent_note_catalog
        (note_id,shop_id,binding_sha,content_version,visibility_version,
        version,available,repair_epoch,event_id)
      VALUES (#{n.id},#{n.shop},#{n.binding},#{n.content},#{n.visibility},
        #{n.version},#{n.available},#{epoch},#{event}) AS incoming
      ON DUPLICATE KEY UPDATE shop_id=incoming.shop_id,binding_sha=incoming.binding_sha,
        content_version=incoming.content_version,visibility_version=incoming.visibility_version,
        version=incoming.version,available=incoming.available,repair_epoch=incoming.repair_epoch,
        event_id=incoming.event_id,verified=0,attempts=0,next_attempt=NULL
      """)
  void record(
      @Param("n") NoteChange note, @Param("epoch") long epoch, @Param("event") String event);

  @Select(
      """
      (SELECT note_id FROM cl_agent_note_source
         WHERE note_id>#{id} ORDER BY note_id LIMIT #{size})
      UNION
      (SELECT note_id FROM cl_agent_note_catalog
         WHERE note_id>#{id} ORDER BY note_id LIMIT #{size})
      ORDER BY note_id LIMIT #{size}
      """)
  List<Long> review(@Param("id") long id, @Param("size") int size);

  @Select(
      """
      SELECT note_id FROM cl_agent_note_source WHERE note_id>#{id} AND note_id<=#{bound}
      ORDER BY note_id LIMIT #{size}
      """)
  List<Long> page(@Param("id") long id, @Param("bound") long bound, @Param("size") int size);

  @Update(
      """
      UPDATE cl_agent_note_control SET baseline=#{baseline},high_id=#{high},
        review_id=#{review},review_next=#{revisit} WHERE id=1
      """)
  void checkpoint(
      @Param("baseline") long baseline,
      @Param("high") long high,
      @Param("review") long review,
      @Param("revisit") boolean revisit);

  @Select(CATALOG + " WHERE verified=0 AND attempts<5"
      + " AND (next_attempt IS NULL OR next_attempt<=NOW(3))"
      + " ORDER BY next_attempt,note_id LIMIT #{size}")
  List<Row> pending(@Param("size") int size);

  @Select(
      """
      SELECT note_id FROM cl_agent_note_catalog WHERE verified=0
      AND repair_epoch=#{epoch} AND attempts<5 LIMIT #{size}
      """)
  List<Long> waiting(@Param("epoch") long epoch, @Param("size") int size);

  @Update(
      """
      UPDATE cl_agent_note_catalog
      SET next_attempt=TIMESTAMPADD(SECOND,2 << attempts,NOW(3)),
        attempts=attempts+1 WHERE event_id=#{event}
      """)
  void reserve(@Param("event") String event);

  @Update(
      """
      UPDATE cl_agent_note_catalog SET verified=1,next_attempt=NULL
      WHERE note_id=#{id} AND version=#{version} AND verified=0
      """)
  void confirm(@Param("id") long id, @Param("version") long version);
}
