ALTER TABLE paper_recognition_object_candidates ALTER COLUMN page_no DROP NOT NULL;
ALTER TABLE paper_recognition_object_candidates ADD COLUMN orphan_reason VARCHAR(32);
