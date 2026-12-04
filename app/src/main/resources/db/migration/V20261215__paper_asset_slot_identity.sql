ALTER TABLE paper_assets
  ADD COLUMN page_id BIGINT,
  ADD COLUMN slot_key VARCHAR(64),
  ADD COLUMN slot_snapshot_json TEXT,
  ADD COLUMN slot_unmatched BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  ADD COLUMN orphan_reason VARCHAR(32);

CREATE INDEX idx_paper_assets_page_slot ON paper_assets (paper_id, page_id, kind, role, status);
