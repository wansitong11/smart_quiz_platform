-- 审查用 PostgreSQL 只读核查，不由迁移或应用自动执行。
-- 所有结果只是候选，不能据此自动删除、合并或修改记录。
-- analysis_task_id 查询要求 V20261203 已部署；部署前需先去掉该列及相应查询。
-- input_task_id 查询要求 V20261206 已部署；部署前需先去掉相应查询。
BEGIN TRANSACTION READ ONLY;

-- 历史试卷练习：相同试卷和内容版本也可能是正常的多次练习。
SELECT s.resume_id, s.paper_content_revision, s.session_id, s.status,
       s.created_at, s.total_questions, s.analysis_task_id,
       COUNT(a.id) AS answer_count
FROM practice_sessions s
LEFT JOIN practice_answers a ON a.session_id = s.id
WHERE s.source_type = 'PAPER'
GROUP BY s.id
ORDER BY s.resume_id, s.paper_content_revision, s.created_at, s.id;

-- 旧版在途切题没有逻辑任务归属，不能自动判完成。
SELECT id, analysis_status, recognition_status, analysis_updated_at
FROM practice_papers
WHERE analysis_task_id IS NULL AND analysis_status IN ('PENDING', 'PROCESSING');

SELECT id, input_status, input_updated_at
FROM practice_papers
WHERE input_task_id IS NULL AND input_status IN ('PENDING', 'PROCESSING', 'FAILED');

-- 原始上传未就绪或历史归属未知，仅报告，不自动重写或删除。
SELECT id, owner_id, input_task_id, input_upload_status, input_upload_attempt_id, input_status
FROM practice_papers
WHERE input_upload_status = 'UPLOAD_PREPARING'
   OR (input_task_id IS NOT NULL AND input_upload_status IS NULL)
   OR owner_id IS NULL;

-- 检查实际数据库是否存在重复答案和缺失会话的摘要。
SELECT session_id, evaluate_status, evaluate_attempt_id, evaluate_heartbeat_at
FROM practice_sessions
WHERE evaluate_task_id IS NULL AND evaluate_status IN ('PENDING', 'PROCESSING', 'FAILED');

SELECT session_id, resume_id, status, paper_content_revision
FROM practice_sessions
WHERE source_type = 'PAPER' AND analysis_task_id IS NULL AND source_analysis_task_id IS NULL
  AND status IN ('CREATED', 'IN_PROGRESS');

SELECT session_id, question_index, COUNT(*) AS duplicate_count
FROM practice_answers
GROUP BY session_id, question_index
HAVING COUNT(*) > 1;

SELECT pa.id, pa.resume_id, pa.practice_session_id, pa.question_count, pa.analyzed_at
FROM paper_analyses pa
LEFT JOIN practice_sessions s ON s.session_id = pa.practice_session_id
WHERE pa.practice_session_id IS NOT NULL AND s.id IS NULL;

-- 多个摘要可以是历次分析；仅列出需人工核对的情况。
SELECT resume_id, COUNT(*) AS analysis_count
FROM paper_analyses
GROUP BY resume_id
HAVING COUNT(*) > 1;

SELECT session_id, COUNT(*) AS duplicate_count
FROM oral_practice_evaluations
GROUP BY session_id
HAVING COUNT(*) > 1;

-- 临时向量可能仍由存活的旧执行写入，列出而不清理。
SELECT metadata->>'kb_target_id' AS knowledge_base_id,
       metadata->>'kb_vector_job_id' AS vector_job_id,
       COUNT(*) AS chunk_count
FROM vector_store
WHERE metadata->>'kb_vector_job_id' IS NOT NULL
GROUP BY metadata->>'kb_target_id', metadata->>'kb_vector_job_id';

-- 仅列出候选对象与引用情况；未引用不代表可以删除。
SELECT candidate.object_key, candidate.paper_id, candidate.input_task_id,
       candidate.attempt_id, candidate.verified, candidate.created_at
FROM paper_input_object_candidates candidate
WHERE NOT EXISTS (SELECT 1 FROM paper_pages page WHERE page.image_key = candidate.object_key)
  AND NOT EXISTS (SELECT 1 FROM paper_assets asset WHERE asset.storage_key = candidate.object_key);

ROLLBACK;
