package com.citylens.agent.tools;

import com.citylens.agent.tools.ShopDiscovery.Query;
import com.citylens.entity.Shop;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 只补充原搜索未覆盖的半径、跨类筛选与推荐资格。严禁把排序或条件拼接进 SQL。 */
@Mapper
public interface DiscoveryMapper {
  String FIELDS = "s.id,s.name,s.type_id,s.area,s.address,s.avg_price,s.score,s.x,s.y,s.sold";
  // 与 RecommendationMapper 的 eligible 共用判断口径。Shop 实体没有 recommendable。
  String ELIGIBLE =
      """
      s.recommendable=1 AND s.name REGEXP '[^[:space:]]' AND s.type_id &gt; 0
      AND s.x BETWEEN -180 AND 180 AND s.y BETWEEN -90 AND 90
      """;
  String DISTANCE =
      """
      (6371000.0 * 2 * ASIN(SQRT(LEAST(1.0,
        POW(SIN(RADIANS(s.y - #{q.y})/2),2)
        + COS(RADIANS(#{q.y})) * COS(RADIANS(s.y))
        * POW(SIN(RADIANS(s.x - #{q.x})/2),2)))))
      """;

  /** 粗筛向外扩，精筛使用球面距离。跨日期变更线或覆盖极点时不裁剪经度。 */
  record Bounds(double south, double north, Double west, Double east, double meters) {
    static Bounds of(Query q) {
      if (q.x() == null) {
        return null;
      }
      int radius = q.radiusMeters() == null ? 5000 : q.radiusMeters();
      double angle = radius / 6371000.0;
      double lat = Math.toDegrees(angle) + 1e-9;
      Double west = null;
      Double east = null;
      if (Math.abs(q.y()) + lat < 90.0) {
        double lon =
            Math.toDegrees(Math.asin(Math.sin(angle) / Math.cos(Math.toRadians(q.y())))) + 1e-9;
        if (Math.abs(q.x()) + lon < 180.0) {
          west = q.x() - lon;
          east = q.x() + lon;
        }
      }
      // 旧 5 公里筛选保留原比较值，其他半径容许经纬度换算带来的亚微米舍入。
      return new Bounds(
          q.y() - lat, q.y() + lat, west, east, radius == 5000 ? radius : radius + 1e-7);
    }
  }

  String FILTERS =
      """
      <if test="q.typeId != null"> AND s.type_id=#{q.typeId} </if>
      <if test="q.keyword != null"> AND s.name LIKE CONCAT('%',TRIM(#{q.keyword}),'%') </if>
      <if test="q.area != null">
        AND (s.area LIKE CONCAT('%',TRIM(#{q.area}),'%')
             OR s.address LIKE CONCAT('%',TRIM(#{q.area}),'%'))
      </if>
      <if test="q.maxPrice != null"> AND s.avg_price &lt;= #{q.maxPrice} </if>
      <if test="q.minScore != null"> AND s.score &gt;= #{q.minScore} </if>
      <if test="bounds != null">
        AND s.y BETWEEN #{bounds.south} AND #{bounds.north}
        <if test="bounds.west != null"> AND s.x BETWEEN #{bounds.west} AND #{bounds.east} </if>
      """
          + " AND "
          + DISTANCE
          + " &lt;= #{bounds.meters}</if>";

  String RANK =
      """
      ORDER BY
      <if test="!preferences.isEmpty()">
        CASE s.type_id
          <foreach collection="preferences" item="type" index="idx">
            WHEN #{type} THEN #{idx}
          </foreach>
          ELSE 5 END ASC,
      </if>
      <choose>
      <when test="order == 'distance'">
      """
          + DISTANCE
          + """
            ASC,
            </when>
            <when test="order == 'price'">
              s.avg_price ASC, <if test="bounds == null"> s.score DESC, </if>
            </when>
            <otherwise>
              s.score DESC, <if test="bounds == null"> s.avg_price ASC, </if>
            </otherwise>
            </choose>
            s.id ASC
            """;

  // 复用同一个 WHERE，避免分页插件改写带正则和球面公式的 COUNT 时丢失条件。
  String FROM =
      " FROM tb_shop s <if test='q.recommend'> JOIN tb_shop_type t ON t.id=s.type_id </if>"
          + "<where><if test='q.recommend'> AND "
          + ELIGIBLE
          + "</if>"
          + FILTERS
          + "</where>";

  @Select({"<script> SELECT", FIELDS, FROM, RANK, "LIMIT #{q.size} OFFSET #{offset}</script>"})
  @Options(timeout = 2)
  List<Shop> filtered(
      @Param("offset") int offset,
      @Param("q") Query query,
      @Param("bounds") Bounds bounds,
      @Param("order") String order,
      @Param("preferences") List<Long> preferences);

  @Select({"<script> SELECT COUNT(*)", FROM, "</script>"})
  @Options(timeout = 2)
  long count(@Param("q") Query query, @Param("bounds") Bounds bounds);

  // 与正式查询共用资格和距离边界。试查不排序、不计数、不读取详情。
  @Select({"<script>SELECT EXISTS(SELECT 1", FROM, "LIMIT 1)</script>"})
  @Options(timeout = 1)
  boolean exists(@Param("q") Query query, @Param("bounds") Bounds bounds);

  @Select({
    "<script>",
    "SELECT",
    FIELDS,
    "FROM tb_shop s JOIN tb_shop_type t ON t.id=s.type_id",
    "WHERE",
    ELIGIBLE,
    "AND s.id IN",
    "<foreach collection='ids' item='id' open='(' close=')' separator=','>#{id}</foreach>",
    "</script>"
  })
  @Options(timeout = 2)
  List<Shop> eligible(@Param("ids") List<Long> ids);
}
