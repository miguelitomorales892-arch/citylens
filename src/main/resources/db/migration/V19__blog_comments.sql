-- 沿用作者的 parent_id 保存根评论、answer_id 保存直接回复对象。
-- 根评论没有被回复人，用 0 表示。保存被回复用户后，列表无需反复向上查询作者。
ALTER TABLE tb_blog_comments ADD COLUMN reply_user_id BIGINT UNSIGNED NOT NULL DEFAULT 0 AFTER answer_id;

-- 只从同笔记的直接被回复评论回填，无法匹配时不猜测作者。
-- 旧表允许状态和点赞数为空，先补齐再收紧约束。显式保留原更新时间，避免批量改写评论时间。
UPDATE tb_blog_comments c
LEFT JOIN tb_blog_comments a ON a.id=c.answer_id AND a.blog_id=c.blog_id
SET c.reply_user_id=IF(c.parent_id=0,0,COALESCE(a.user_id,0)),
    c.status=COALESCE(c.status,0),
    c.liked=COALESCE(c.liked,0),
    c.update_time=c.update_time;

-- 原 TINYINT(1) 容易被驱动按布尔值处理，无法表达四种状态。删除只清空正文，不移除楼层。
-- 同组按编号翻页，统计直接回复时另按 answer_id 查找，两个索引均包含笔记归属。
ALTER TABLE tb_blog_comments
    MODIFY COLUMN status TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '0 正常，1 举报，2 隐藏，3 已删除',
    MODIFY COLUMN liked INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '点赞数',
    ADD KEY idx_comment_group (blog_id,parent_id,id,status),
    ADD KEY idx_comment_answer (blog_id,answer_id,status);

-- 同一人对同一条评论最多点赞一次。关系和计数由同一个数据库事务修改。
CREATE TABLE tb_comment_like (
    comment_id BIGINT UNSIGNED NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (comment_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
