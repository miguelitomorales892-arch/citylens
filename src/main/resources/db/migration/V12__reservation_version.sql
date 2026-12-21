-- Redis 预占尚未写入 MySQL 时约定为版本 0。持久预约从 1 开始，
-- 同一订单每次状态迁移都加一，避免同毫秒的复核、重试和成功被前端错当成同一个事件。
ALTER TABLE tb_seckill_reservation ADD COLUMN state_version BIGINT NOT NULL DEFAULT 1;
