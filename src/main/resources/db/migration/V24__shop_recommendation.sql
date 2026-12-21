-- 原始店铺没有单独的推荐开关，默认继续参与推荐，保留已有数据。
-- 下架时只从推荐候选中移除，不删除店铺、历史订单和行为记录。
ALTER TABLE tb_shop ADD COLUMN recommendable TINYINT NOT NULL DEFAULT 1
    COMMENT '是否允许推荐，1 允许，0 下架';
