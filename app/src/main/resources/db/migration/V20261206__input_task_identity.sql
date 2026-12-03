ALTER TABLE practice_papers ADD COLUMN input_task_id VARCHAR(36);
ALTER TABLE practice_papers ADD COLUMN input_billing_date DATE;
CREATE TABLE input_quota_cutover (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    active BOOLEAN NOT NULL DEFAULT FALSE,
    baseline_date DATE
);
INSERT INTO input_quota_cutover (id, active) VALUES (1, FALSE);
CREATE TABLE input_quota_days (
    owner_key VARCHAR(64) NOT NULL,
    billing_date DATE NOT NULL,
    pages INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_key, billing_date)
);
CREATE TABLE input_quota_ledger (
    input_task_id VARCHAR(36) PRIMARY KEY,
    owner_key VARCHAR(64) NOT NULL,
    billing_date DATE NOT NULL,
    pages INTEGER NOT NULL,
    FOREIGN KEY (owner_key, billing_date) REFERENCES input_quota_days(owner_key, billing_date)
);
CREATE TABLE paper_input_routes (
    input_task_id VARCHAR(36) PRIMARY KEY,
    paper_id BIGINT NOT NULL REFERENCES practice_papers(id) ON DELETE CASCADE,
    downstream_type VARCHAR(20) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    delivered_at TIMESTAMP
);
