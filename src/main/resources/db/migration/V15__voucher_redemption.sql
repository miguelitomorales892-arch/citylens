-- 登录只证明用户身份，核销还要求该用户得到当前店铺的授权。
-- 不预置任何店员。撤销某家门店的授权时，不影响同一店员在其他门店的权限。
CREATE TABLE tb_shop_operator (
    shop_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    PRIMARY KEY (shop_id, user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 一单只保留一个当前凭证。重新出示时轮换摘要，核销成功后原行作为操作记录保留。
-- 不关联可撤销的店员授权行，避免员工离职后无法追溯曾经发生的核销。
CREATE TABLE tb_voucher_redemption (
    order_id BIGINT NOT NULL PRIMARY KEY,
    shop_id BIGINT NOT NULL,
    -- 仅保存随机凭证的 SHA-256 十六进制摘要，数据库里的值不能直接用于核销。
    token_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    issued_at DATETIME(3) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    operator_id BIGINT NULL,
    redeemed_at DATETIME(3) NULL,
    UNIQUE KEY uk_redemption_token (token_hash),
    -- 店员和核销时间同时写入，尚未使用的凭证没有核销人和核销时间。
    CONSTRAINT ck_redemption_operator CHECK ((operator_id IS NULL) = (redeemed_at IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
