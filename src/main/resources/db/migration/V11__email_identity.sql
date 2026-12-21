-- 保留原有手机唯一索引和用户主键，历史订单、关注和签到始终归属于同一个用户。
-- 主键防止并发换绑，唯一索引防止同一邮箱同时成为两个人的登录凭据。
CREATE TABLE tb_user_email (
    user_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    email VARCHAR(254) CHARACTER SET ascii COLLATE ascii_general_ci NOT NULL,
    bound_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_account_email (email),
    CONSTRAINT fk_email_user FOREIGN KEY (user_id) REFERENCES tb_user (id)
) ENGINE=InnoDB;
