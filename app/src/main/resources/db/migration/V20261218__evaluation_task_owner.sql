ALTER TABLE practice_sessions ADD COLUMN evaluate_task_owner_id BIGINT;

UPDATE practice_sessions SET evaluate_task_owner_id = owner_id
WHERE evaluate_task_id IS NOT NULL AND evaluate_task_owner_id IS NULL
  AND owner_id IS NOT NULL AND evaluate_status IN ('PENDING', 'PROCESSING');
