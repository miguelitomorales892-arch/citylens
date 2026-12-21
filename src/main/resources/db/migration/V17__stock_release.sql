-- 每一笔已建单的秒杀订单至多归还一份库存。以订单号作主键，
-- 即使消息重投、管理员再次补偿，也不能为同一订单同时登记两次归还。
CREATE TABLE tb_stock_release (
    order_id BIGINT NOT NULL PRIMARY KEY,
    voucher_id BIGINT NOT NULL,
    reason VARCHAR(128) NOT NULL,
    -- 两个值与 MySQL 加库存一起提交。记录存在即说明数据库已归还，不因 Redis 超时再次加一。
    before_stock INT NOT NULL,
    after_stock INT NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING 待同步 Redis，DONE 已同步或已重新发布',
    -- 逐笔同步成功时才能知道 Redis 的前后值。整场重建不伪造单笔计数，保留 NULL。
    redis_before INT NULL,
    redis_after INT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY idx_release_voucher_state (voucher_id, state),
    CONSTRAINT ck_release_delta CHECK (before_stock >= 0 AND after_stock = before_stock + 1),
    CONSTRAINT ck_release_state CHECK (state IN ('PENDING','DONE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
