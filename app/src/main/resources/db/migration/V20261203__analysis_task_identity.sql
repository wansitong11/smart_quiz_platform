ALTER TABLE practice_papers ADD COLUMN analysis_task_id VARCHAR(36);
ALTER TABLE practice_sessions ADD COLUMN analysis_task_id VARCHAR(36);
CREATE UNIQUE INDEX uk_practice_sessions_analysis_task_id
    ON practice_sessions (analysis_task_id) WHERE analysis_task_id IS NOT NULL;
