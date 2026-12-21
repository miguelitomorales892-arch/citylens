-- 订单状态描述券是否可用，支付单状态描述渠道的处理结果。
-- 以订单号为主键，让重复请求复用首次创建的支付单，不能通过切换渠道再建一条。
CREATE TABLE tb_channel_payment (
    order_id BIGINT NOT NULL PRIMARY KEY,
    channel VARCHAR(16) NOT NULL,
    payment_no VARCHAR(64) NOT NULL,
    -- 金额来自建单时保存的价格快照，按分存储，避免展示价格变动及浮点舍入影响核对。
    amount_cents BIGINT NOT NULL,
    -- 支付结果尚未返回时没有渠道流水号。保持 NULL，允许同一渠道有多笔待确认支付。
    channel_trade_no VARCHAR(96) NULL,
    state VARCHAR(24) NOT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    -- 本系统支付单号全局唯一。渠道返回的流水号只在该渠道内唯一，不能给两张订单入账。
    UNIQUE KEY uk_channel_payment_no (payment_no),
    UNIQUE KEY uk_channel_trade (channel, channel_trade_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
