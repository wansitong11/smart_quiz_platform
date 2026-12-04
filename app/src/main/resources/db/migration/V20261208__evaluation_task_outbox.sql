ALTER TABLE practice_sessions ADD COLUMN evaluate_task_id VARCHAR(36);

CREATE TABLE interview_evaluation_outbox (
    session_id VARCHAR(36) NOT NULL,
    evaluate_task_id VARCHAR(36) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    delivered_at TIMESTAMP,
    PRIMARY KEY (session_id, evaluate_task_id)
);
