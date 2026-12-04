ALTER TABLE paper_assets ADD COLUMN content_sha256 VARCHAR(64);
ALTER TABLE paper_assets ADD COLUMN content_length BIGINT;
