-- 订单状态流水与订单在同一事务内落库。原来的事件历史由异步投影写入，
-- 消费有延迟且无法表达退款中的中间状态，不能作为提交时的操作记录。
CREATE TABLE tb_order_transition (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    from_status TINYINT NULL,
    to_status TINYINT NOT NULL,
    reason VARCHAR(160) NOT NULL,
    business_ref VARCHAR(100) NOT NULL,
    occurred_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_transition_action (order_id,business_ref,to_status),
    KEY idx_transition_order (order_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
