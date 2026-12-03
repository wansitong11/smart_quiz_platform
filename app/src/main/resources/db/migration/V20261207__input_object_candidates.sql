CREATE TABLE paper_input_object_candidates (
    object_key VARCHAR(500) PRIMARY KEY,
    paper_id BIGINT NOT NULL,
    input_task_id VARCHAR(36) NOT NULL,
    attempt_id VARCHAR(36) NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    content_length BIGINT NOT NULL,
    verified BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL
);
