-- Combined sites only. Separate Agent ledger, never part of the Java Flyway baseline.
CREATE TABLE IF NOT EXISTS cl_agent_checkout (
    draft_id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    user_id BIGINT NOT NULL,
    login_hash CHAR(64) CHARACTER SET ascii NOT NULL,
    key_hash CHAR(64) CHARACTER SET ascii NOT NULL UNIQUE,
    proof_hash CHAR(64) CHARACTER SET ascii NULL,
    generation CHAR(32) CHARACTER SET ascii NOT NULL,
    turn_id VARCHAR(80) CHARACTER SET ascii NOT NULL,
    session_id CHAR(32) CHARACTER SET ascii NOT NULL,
    turn_version BIGINT NOT NULL,
    list_version CHAR(32) CHARACTER SET ascii NOT NULL,
    shop_id BIGINT NOT NULL,
    shop_name VARCHAR(255) NOT NULL,
    voucher_id BIGINT NOT NULL,
    title VARCHAR(255) NOT NULL,
    rules TEXT NOT NULL,
    rule_version VARCHAR(24) NOT NULL,
    pay_cents BIGINT NOT NULL,
    face_cents BIGINT NOT NULL,
    cancel_count BIGINT NOT NULL DEFAULT 0,
    expires_at_ms BIGINT NOT NULL,
    order_id BIGINT NULL,
    created_here BOOLEAN NULL,
    CHECK (pay_cents>=0 AND face_cents>=pay_cents),
    CHECK ((order_id IS NULL AND proof_hash IS NOT NULL AND created_here IS NULL)
        OR (order_id IS NOT NULL AND proof_hash IS NULL AND created_here IS NOT NULL)),
    INDEX owner_result (user_id,order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
