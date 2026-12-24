package com.citylens.agent.checkout;

import com.citylens.agent.checkout.CheckoutInput.Selection;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 仅组合版使用。数据库不保存登录令牌、幂等键或确认凭据原值。 */
@Mapper
public interface CheckoutMapper {
  String READ =
      "SELECT draft_id,user_id,login_hash,key_hash,proof_hash,generation,turn_id,"
          + "session_id,turn_version,list_version,shop_id,shop_name,voucher_id,title,rules,"
          + "rule_version,pay_cents,face_cents,cancel_count,expires_at_ms,order_id"
          + " FROM cl_agent_checkout WHERE user_id=#{user} AND draft_id=#{draft}";

  record Saved(
      String id,
      long user,
      String loginHash,
      String keyHash,
      String proofHash,
      String generation,
      String turn,
      String session,
      long version,
      String list,
      long shop,
      String shopName,
      long voucher,
      String title,
      String rules,
      String ruleVersion,
      long pay,
      long face,
      long cancellations,
      long expires,
      Long order) {
    Selection selection() {
      return new Selection(turn, session, version, list, shop, voucher);
    }

    @Override
    public String toString() {
      return "Saved[redacted]";
    }
  }

  @Insert(
      """
      INSERT INTO cl_agent_checkout
      (draft_id,user_id,login_hash,key_hash,proof_hash,generation,turn_id,session_id,
       turn_version,list_version,shop_id,shop_name,voucher_id,title,rules,rule_version,
       pay_cents,face_cents,cancel_count,expires_at_ms)
      VALUES (#{s.id},#{s.user},#{s.loginHash},#{s.keyHash},#{s.proofHash},#{s.generation},
       #{s.turn},#{s.session},#{s.version},#{s.list},#{s.shop},#{s.shopName},#{s.voucher},
       #{s.title},#{s.rules},#{s.ruleVersion},#{s.pay},#{s.face},#{s.cancellations},#{s.expires})
      """)
  @Options(timeout = 2)
  int create(@Param("s") Saved draft);

  @Select(READ)
  @Options(timeout = 2)
  Saved read(@Param("user") long user, @Param("draft") String draft);

  @Select(READ + " FOR UPDATE")
  Saved lock(@Param("user") long user, @Param("draft") String draft);

  @Select("SELECT name FROM tb_shop WHERE id=#{shop}")
  @Options(timeout = 2)
  String name(@Param("shop") long shop);

  @Select(
      "SELECT COUNT(*) FROM tb_voucher_order"
          + " WHERE user_id=#{user} AND voucher_id=#{voucher} AND status=4")
  @Options(timeout = 2)
  long cancellations(@Param("user") long user, @Param("voucher") long voucher);

  @Update(
      """
      UPDATE cl_agent_checkout SET order_id=#{order},created_here=#{created},proof_hash=NULL
      WHERE draft_id=#{s.id} AND user_id=#{s.user} AND order_id IS NULL
        AND proof_hash=#{s.proofHash} AND expires_at_ms>#{now}
      """)
  int complete(
      @Param("s") Saved draft,
      @Param("order") Long order,
      @Param("created") boolean created,
      @Param("now") long now);
}
