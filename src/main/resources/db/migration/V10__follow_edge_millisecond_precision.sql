-- Feed 事件在 Outbox 中按毫秒保存，关注记录原来只保留到秒。
-- 同一秒内先发文后关注时，丢掉毫秒会使 created_at <= publishedAt 把新粉丝也选进来。
-- 列和默认值一起改为毫秒，继续使用数据库时钟，与发布事件共用同一时间基准。
-- 保留已执行的 V1 迁移及历史关系。旧数据已经丢失的毫秒无法还原，仍按原记录时间判断。
ALTER TABLE tb_follow_edge
    MODIFY COLUMN created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3);
