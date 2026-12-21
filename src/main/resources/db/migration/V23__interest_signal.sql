-- 只保留能够归属到登录用户和店铺分类的行为。以原事件编号作主键，
-- 即使同一条行为被重复投递或再次补录，也不会给用户的兴趣累计两次分数。
CREATE TABLE tb_interest_signal (
    event_id VARCHAR(64) NOT NULL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    shop_id BIGINT NOT NULL,
    type_id BIGINT UNSIGNED NOT NULL,
    action VARCHAR(16) NOT NULL,
    -- 旧版事件没有业务对象编号，保留 NULL，不能凭店铺猜测某次支付和退款属于同一订单。
    object_id BIGINT NULL,
    occurred_at_ms BIGINT NOT NULL,
    KEY idx_interest_user_time (user_id,occurred_at_ms,event_id),
    KEY idx_interest_user_action (user_id,action,occurred_at_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 上线时从已有持久事件建立第一批记录。匿名访问、没有门店的关注、分类缺失的门店均不参与。
-- 保留退款和先前的点赞记录，查询时再判断撤销关系，以便按给定截止时间重新计算。
INSERT INTO tb_interest_signal(event_id,user_id,shop_id,type_id,action,object_id,occurred_at_ms)
SELECT e.event_id,e.user_id,e.shop_id,s.type_id,e.action,e.object_id,e.occurred_at_ms
FROM tb_behavior_event e JOIN tb_shop s ON s.id=e.shop_id
WHERE e.user_id>0 AND s.type_id>0;
