-- 自增编号的分配顺序未必等于事务提交顺序。为每位收件人保留一行锁，
-- 发送时先占有该行再写消息，防止同一收件人先读到大编号、恢复连接后跳过晚提交的小编号。
CREATE TABLE tb_inbox_lock (
    recipient_id BIGINT NOT NULL PRIMARY KEY
) ENGINE=InnoDB;

-- 消息只存业务引用，不复制评论正文。原文删除后仍可保留提醒，列表查询时重新判断能否跳转。
CREATE TABLE tb_inbox (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    kind VARCHAR(16) NOT NULL,
    event_key VARCHAR(255) NOT NULL,
    recipient_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    target_id BIGINT NOT NULL,
    source_id BIGINT NOT NULL,
    read_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    -- 事件可通知多名用户，也可产生多类提醒。只有三者相同才是同一封通知的重复投递。
    UNIQUE KEY uk_inbox_event_recipient_kind (event_key,recipient_id,kind),
    -- 全部、按类型浏览和未读统计分别走对应的索引，避免扫描其他人的消息。
    KEY idx_inbox_page (recipient_id,id),
    KEY idx_inbox_kind (recipient_id,kind,id),
    KEY idx_inbox_unread (recipient_id,read_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
