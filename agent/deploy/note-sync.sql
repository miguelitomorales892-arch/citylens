-- MySQL 8, combined sites only. Deliberately outside Flyway.
-- No foreign keys, triggers, or writes on any business table.
CREATE TABLE IF NOT EXISTS cl_agent_note_source (
    note_id BIGINT PRIMARY KEY,
    shop_id BIGINT NOT NULL,
    author_id BIGINT NOT NULL,
    content_sha CHAR(64) CHARACTER SET ascii NOT NULL,
    content_version BIGINT NOT NULL,
    visibility_version BIGINT NOT NULL,
    synthetic BOOLEAN NOT NULL DEFAULT FALSE,
    approved BOOLEAN NOT NULL DEFAULT FALSE,
    visible BOOLEAN NOT NULL DEFAULT FALSE,
    withdrawn BOOLEAN NOT NULL DEFAULT TRUE,
    CHECK (note_id > 0 AND shop_id > 0 AND author_id > 0),
    CHECK (content_version > 0 AND visibility_version > 0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS cl_agent_note_control (
    id TINYINT PRIMARY KEY CHECK (id=1),
    running BOOLEAN NOT NULL DEFAULT FALSE,
    budget_ok BOOLEAN NOT NULL DEFAULT FALSE,
    batch_size INT NOT NULL DEFAULT 10 CHECK (batch_size BETWEEN 1 AND 10),
    repair_epoch BIGINT NOT NULL DEFAULT 1 CHECK (repair_epoch > 0),
    baseline BIGINT NULL,
    high_id BIGINT NOT NULL DEFAULT 0,
    review_id BIGINT NOT NULL DEFAULT 0,
    review_next BOOLEAN NOT NULL DEFAULT FALSE
) ENGINE=InnoDB;

-- The catalog row doubles as a compacting transactional outbox.
-- Superseding an event invalidates the old identifier, even after Kafka replay.
CREATE TABLE IF NOT EXISTS cl_agent_note_catalog (
    note_id BIGINT PRIMARY KEY,
    shop_id BIGINT NOT NULL,
    binding_sha CHAR(64) CHARACTER SET ascii NOT NULL,
    content_version BIGINT NOT NULL,
    visibility_version BIGINT NOT NULL,
    version BIGINT NOT NULL,
    available BOOLEAN NOT NULL,
    repair_epoch BIGINT NOT NULL,
    event_id CHAR(32) CHARACTER SET ascii NOT NULL UNIQUE,
    verified BOOLEAN NOT NULL DEFAULT FALSE,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt DATETIME(3) NULL,
    INDEX due (verified, next_attempt, note_id)
) ENGINE=InnoDB;

-- Initialize a new demo only. Never resume a paused worker on restart.
INSERT INTO cl_agent_note_control(id, running, budget_ok, batch_size)
VALUES (1, TRUE, TRUE, 4) ON DUPLICATE KEY UPDATE id = 1;
