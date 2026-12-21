-- 点赞目标是笔记，关注目标是用户；同一个数字在两种关系中含义不同。
-- 取消后保留版本行。否则下次重新建立关系时版本从 1 开始，迟到的旧消息可能覆盖新状态。
CREATE TABLE tb_social_revision (
    kind VARCHAR(16) NOT NULL,
    user_id BIGINT NOT NULL,
    target_id BIGINT NOT NULL,
    revision BIGINT NOT NULL,
    active TINYINT NOT NULL COMMENT '最后一次有效操作，1 建立关系，0 取消关系',
    PRIMARY KEY (kind,user_id,target_id),
    CONSTRAINT ck_social_kind CHECK (kind IN ('LIKE','FOLLOW')),
    CONSTRAINT ck_social_revision CHECK (revision > 0),
    CONSTRAINT ck_social_active CHECK (active IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 原始演示数据仅有点赞总数，无法还原每位点赞人。保留这部分历史数量，后续对账时只叠加真实关系。
-- 已经出现在 tb_blog_like 中的点赞不能再次计入基线，新建笔记默认从零开始。
ALTER TABLE tb_blog ADD COLUMN like_baseline INT NOT NULL DEFAULT 0;

-- liked 为无符号数且可能为空。先转有符号数再相减，关系数超过总数时按零处理，避免下溢。
-- 显式保留原更新时间，避免迁移历史基线被误认为用户编辑了笔记。
UPDATE tb_blog b
LEFT JOIN (
    SELECT blog_id,COUNT(*) AS known_likes FROM tb_blog_like GROUP BY blog_id
) l ON l.blog_id=b.id
SET b.like_baseline=GREATEST(0,CAST(COALESCE(b.liked,0) AS SIGNED)
                               - CAST(COALESCE(l.known_likes,0) AS SIGNED)),
    b.update_time=b.update_time;
