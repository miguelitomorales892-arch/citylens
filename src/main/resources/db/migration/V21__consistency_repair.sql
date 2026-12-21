-- 保留原来的联合主键处理关系变更，增加与版本号分离的巡检游标。
-- 更新已有关系时只递增 revision，不能改变 scan_id，否则一轮巡检可能反复扫到活跃用户。
ALTER TABLE tb_social_revision
    ADD COLUMN scan_id BIGINT NOT NULL AUTO_INCREMENT,
    ADD COLUMN updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    ADD UNIQUE KEY uk_social_scan_id (scan_id),
    ADD KEY idx_social_kind_scan (kind,scan_id);

-- 第 08 项上线前已有的点赞、关注也需要巡检。只补缺失的版本，已有版本和取消记录保持原样。
-- 只按关系表中已有的用户和目标补录，笔记历史点赞基线不能用于虚构点赞人。
INSERT INTO tb_social_revision(kind,user_id,target_id,revision,active)
SELECT 'LIKE',l.user_id,l.blog_id,1,1
FROM tb_blog_like l
LEFT JOIN tb_social_revision r ON r.kind='LIKE' AND r.user_id=l.user_id AND r.target_id=l.blog_id
WHERE r.scan_id IS NULL;

INSERT INTO tb_social_revision(kind,user_id,target_id,revision,active)
SELECT 'FOLLOW',f.user_id,f.follow_user_id,1,1
FROM tb_follow_edge f
LEFT JOIN tb_social_revision r ON r.kind='FOLLOW' AND r.user_id=f.user_id AND r.target_id=f.follow_user_id
WHERE r.scan_id IS NULL;

-- 批量巡检针对同一用户、同一目标查最近 30 秒的投递任务，不能逐条扫描整个 Outbox。
ALTER TABLE tb_business_outbox
    ADD KEY idx_outbox_social_window (kind,user_id,aggregate_id,created_at,state);

-- 同一对象可经历多轮检查和修复。保留每次结果，避免新一轮巡检覆盖上次差异和尝试次数。
CREATE TABLE tb_consistency_repair (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    kind VARCHAR(16) NOT NULL,
    user_id BIGINT NOT NULL,
    target_id BIGINT NOT NULL,
    before_value TEXT NULL,
    after_value TEXT NULL,
    state VARCHAR(32) NOT NULL,
    attempts INT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_repair_history (kind,user_id,target_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
