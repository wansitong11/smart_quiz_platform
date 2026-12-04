CREATE TABLE paper_recognition_object_candidates (
  object_key VARCHAR(1024) PRIMARY KEY,
  paper_id BIGINT NOT NULL,
  recognition_task_id VARCHAR(36) NOT NULL,
  recognition_attempt_id VARCHAR(36) NOT NULL,
  owner_id BIGINT NOT NULL,
  page_no INTEGER NOT NULL,
  page_attempt_id VARCHAR(36) NOT NULL,
  sha256 VARCHAR(64) NOT NULL,
  content_length BIGINT NOT NULL,
  verified BOOLEAN NOT NULL DEFAULT FALSE,
  state VARCHAR(20) NOT NULL DEFAULT 'PREPARING',
  upload_epoch BIGINT NOT NULL DEFAULT 0,
  lease_until TIMESTAMP(6),
  created_at TIMESTAMP(6) NOT NULL
);

CREATE INDEX idx_recognition_candidates_attempt ON paper_recognition_object_candidates
  (paper_id, recognition_task_id, recognition_attempt_id, page_no, page_attempt_id);
