-- 原有事件只有门店、用户、动作和时间，统一标为第一版。
-- 缺少的来源、业务对象与访客标识保留为空，不按当前资料猜测历史行为。
ALTER TABLE tb_behavior_event
    ADD COLUMN schema_version INT NOT NULL DEFAULT 1 COMMENT '行为事件结构版本',
    ADD COLUMN `source` VARCHAR(32) NULL COMMENT '事件产生时的业务来源',
    ADD COLUMN object_id BIGINT NULL COMMENT '本次操作对应的业务对象编号',
    ADD COLUMN visitor_id VARCHAR(64) NULL COMMENT '访客标识，不能替代已登录用户编号',
    -- 分析时先限定门店或用户，再按实际发生时间取区间。保留原有时间桶索引供热榜使用。
    ADD KEY idx_behavior_shop_occurred (shop_id,occurred_at_ms),
    ADD KEY idx_behavior_user_occurred (user_id,occurred_at_ms);
