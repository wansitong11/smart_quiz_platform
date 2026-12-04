# 异步任务收尾与恢复加固方案（8 条链路）

> 状态：方案待确认，未开始改代码。依据为 2026-12-03 对 `eelpout` 工作区的静态排查与 19:25 / 19:40 两次线上复现（paper 7）。

## 0. 一句话结论

异步任务普遍是「先写业务数据、后写完成状态」，恢复逻辑又只会「超时后整单重跑」，两者叠加导致：进程中断留下半成品、重跑产生重复数据、前端因状态未完成而让用户干等。修复核心是把**收尾做成幂等**、把**恢复改成先对账再重跑**，并按链路差异分别处理。

## 1. 通用根因

1. 状态机 `PENDING → PROCESSING → COMPLETED/FAILED`，但「写业务数据」和「写完成状态」不在同一个事务/幂等步骤里，中间断点留下半成品。
2. 各 RecoveryScheduler 对超时 `PROCESSING` 的默认动作是「重置回待处理 + 重新投递」，整单重做，不看已经写了什么。
3. Redis 消息被 worker 崩溃后重领时，数据库仍是 `PROCESSING`，业务条件领取失败，基类直接 ACK 丢弃消息；后续是否恢复完全依赖各数据库扫描器，存在无兜底窗口。
4. 前端多处只以状态字段（`analysis_status` / `input_status` / `recognition_status` / `question_status` / `evaluate_status` / `vector_status` / `question_gen_status`）决定用户能否进入，状态卡住就卡 UI。

## 2. 统一修复原则

- **P0 幂等收尾**：每个任务把「业务产物 + 完成状态」做成可重入的 `finish`；重复调用无害。
- **P1 对账再重跑**：恢复前先查是否已有可用产物，有则直接补齐完成，无才重投整单。
- **P2 带代次的条件更新**：`COMPLETED` / `FAILED` 更新必须同时校验 `attemptId`（或 `jobId` / `taskId`），防止新旧执行互相覆盖。
- **P3 前端以产物为准**：后端详情接口返回「可用性」信号（如 `resumableSessionId`、`available`），状态只用于提示。
- **P4 兜底清理**：可重试的临时产物（对象存储、临时向量）带任务标识，对账时清理残留。

## 3. 分链路方案

### A. 试卷输入 paper-input

- 现状：`PaperInputStreamConsumer` + `PaperInputRecoveryScheduler`。完成前已写 `paper_pages`、页图对象存储、`practice_papers` 来源/页数，视觉页还累计 Redis 配额 `paper:recognition:pages:{owner}:{date}` 并投递下游识别。
- 风险：中断留下半成品页/已扣配额；重跑先清理重建，但配额会重复累计、下游可能重复投递，对象存储残留无法保证清理。
- 修法：
  1. 页与页图写入带 `input_attempt_id`，重跑时按 attempt 清理后再重建，配额改为「先判断该 attempt 是否已累计，未累计才加」。
  2. 下游识别投递改成幂等（见 B 的 attempt 幂等），或先查已投递标记。
  3. `finish` 幂等：`input_status` 条件更新带 `input_attempt_id`。

### B. 试卷识别 paper-recognition

- 现状：`PaperRecognitionStreamConsumer` + `PaperRecognitionRecoveryScheduler`。逐页写 `paper_pages` 文本/几何/状态，可能写 `paper_assets` 与对象存储裁图；整卷完成才把 `recognition_status` 置 `NEEDS_REVIEW`。
- 风险：中断留下「部分页已识别、整卷仍 PROCESSING」；重跑已能复用已完成页（页领取 + 代次 + `(paper_id,page_no)` 唯一约束），但资源上传与页完成之间仍有残留窗口。
- 修法：
  1. 保留「已完成页复用」的页级幂等，补齐「页图对象 key 带 page 代次，页完成后再清理旧 key」。
  2. 整卷完成/失败更新带 `recognition_attempt_id` 条件，防止旧执行覆盖新执行。

### C. 试卷切题 resume-analyze（本次复现点）

- 现状：`PaperExtractionStreamConsumer` + `PaperExtractionRecoveryScheduler`。完成前先回填 `resume_text`、建文字页、创建 `practice_sessions`（每次随机新会话 ID）+ Redis `interview:session:{id}`，再写 `paper_analyses`，最后 `analysis_status=COMPLETED`。
- 风险：会话创建后、摘要/完成前中断 → 孤立会话；恢复重跑 → 重复会话；`paper 7` 的两份练习即由此而来。**另有恢复盲区**：`ResumePersistenceService` 写摘要时把 `recognition_status` 从 `EXTRACTING` 改成 `READY`，而 `ResumeRepository.findStaleExtractableByAnalysisStatus` 只接受 `NONE` / `EXTRACTING`，扫描件在摘要写入后、标完成前崩溃会永久停在 `PROCESSING`。
- 修法：
  1. 创建会话前按 `(resumeId, contentRevision, sourceType=PAPER)` 查已有 `CREATED/IN_PROGRESS` 会话，有则复用，不新建。
  2. 抽可重入 `finishExtraction(paperId, attemptId, result, sessionId)`：先补/写 `paper_analyses`（指向已有会话），再条件更新 `analysis_status`（带 attemptId）。
  3. 恢复调度器改为「先对账再重跑」：`PROCESSING` 且已有会话 → 直接 `finish`；无会话才重置重投。
  4. 修复恢复盲区：`findStaleExtractableByAnalysisStatus` 增加 `recognition_status IN ('NONE','EXTRACTING','READY')`，或在 claim 失败/重领时统一走 `finishIfSessionExists`。
  5. 数据库兜底：`practice_sessions` 加部分唯一索引 `(resume_id, paper_content_revision) WHERE source_type='PAPER' AND status IN ('CREATED','IN_PROGRESS')`，防并发插重。

### D. 面试出题 interview question-gen

- 现状：`InterviewQuestionGenStreamConsumer` + `QuestionGenRecoveryScheduler`。`markCompleted` 是空钩子，`SessionQuestionGenerationService` 用带 `attemptId` 的条件更新在**同一事务**里写 `paper_json`、题数、`question_status=COMPLETED`，之后刷新 Redis 缓存。
- 风险：提交前崩溃只留壳会话；提交后崩溃状态已完成，重投会跳过。模型调用可能重复，但不会产生第二份持久化题目。
- 修法：基本保持，仅补「缓存刷新幂等/可回源」的确认（代码已支持回源数据库），无需大改。可作为其它链路的参照模板。

### E. 面试评分 evaluate

- 现状：`EvaluateStreamConsumer` + `EvaluateRecoveryScheduler`。先事务更新 `practice_sessions` 总分/反馈/`status=EVALUATED` 与 `practice_answers` 逐题评分，再写错题本与尝试事件，最后 `evaluate_status=COMPLETED`。
- 风险：中断留下「报告已写、错题本未写完、状态仍 PROCESSING」；重跑覆盖同一会话报告与评分，错题事件虽按会话+题号去重，但若重评分结果变化，已存在事件与新评分不一致。另：完成/失败更新只校验 `PROCESSING` 不校验 `attemptId`（`InterviewSessionRepository`），存在并发覆盖；恢复器只扫 `PROCESSING` 不扫 `PENDING`，且「先重置 PENDING 再发消息」之间中断会卡在 `PENDING`。
- 修法：
  1. 完成/失败更新加 `attemptId` 条件。
  2. 评分与错题事件写入带任务代次，重跑先清该代次旧事件再写，保证与最新评分一致。
  3. 恢复器补齐 `PENDING` 扫描分支；「重置 + 投递」做成两步可恢复（先投递成功再改状态，或失败回滚）。

### F. 语音评估 voice evaluate

- 现状：`VoiceEvaluateStreamConsumer`，无独立 RecoveryScheduler；`VoiceInterviewWebSocketHandler` 每分钟调 `cleanupStaleSessions`：`PENDING` 超 3 分钟补投，`PROCESSING` 超 30 分钟直接置 `FAILED`（不自动重跑）。完成前已写 `oral_practice_evaluations`，非空结果每次新插实体且 `session_id` 有唯一约束。
- 风险：中断留下「结果已存在、状态仍处理中」，超时转失败；若被手动重试，重插可能撞唯一约束。
- 修法：
  1. 评估结果写入改为「按 `session_id` upsert」，与 `evaluate_status` 同事务。
  2. `PROCESSING` 超时转 `FAILED` 保留为兜底，但失败前先检查是否已有可用结果，有则改为完成，避免误标失败。

### G. 知识库出题 KB question-gen

- 现状：`QuestionGenStreamConsumer` + `QuestionGenerationRecoveryScheduler`。`markCompleted` 空钩子；`QuestionGenerationStateService` 在一个事务 + 行锁 + `taskId` 校验下追加 `knowledge_base_questions` 并置 `question_gen_status=COMPLETED`。恢复超时 `PROCESSING` 重置为 `QUEUED` 再投递，沿用同一 `taskId`。
- 风险：提交前崩溃无本次已提交题目；提交后状态已完成。模型调用可能重复，但不会重复追加。应用层按题干去重，非语义去重。
- 修法：基本保持；可选补「生成请求幂等键 + 规范题干唯一索引」，降低重复调用模型造成的近似重复题。

### H. 知识库向量化 vectorize

- 现状：`VectorizeStreamConsumer` + `VectorizeRecoveryScheduler`。先分批写 `vector_store`（临时 `kb_id` + 随机 `vector_job_id`），再校验代次、事务里删旧正式向量、提升新向量、更新分块快照，最后 `vector_status=COMPLETED`。
- 风险：提升前崩溃留下临时向量（异常清理不一定执行）；提升后、完成前崩溃则正式向量已可用但状态 `PROCESSING`，重跑会重新生成并替换，重复计算且可能遗留临时向量。
- 修法：
  1. 临时向量统一带 `vector_job_id`，重跑/对账时清理同知识库的非当前 job 临时向量。
  2. 「删除旧 + 提升新 + 更新快照 + 标完成」收进同一事务或可重入 finish；标完成带 job 代次条件。
  3. 对账：`PROCESSING` 且已有正式向量 → 直接补标完成并清理临时向量。

## 4. 通用基础设施改动

- `AbstractStreamConsumer`：业务 claim 失败（状态非 `PENDING`）时，不再静默 ACK，而是回调各消费者的 `reconcile(payload)`，由业务按「已有产物补完成 / 无产物重投 / 已结束忽略」处理。
- 恢复调度器统一模板：`scan stale → reconcile（有产物补完成）→ 才 reset + 重投`；补齐缺失的扫描分支（E 的 `PENDING`、C 的 `READY` 盲区）。
- 状态更新统一带 `attemptId` / `jobId` / `taskId` 条件；新增一个共享的 `IdempotentFinish` 帮助类供各消费者复用。
- 所有临时产物（对象存储 key、临时向量）统一带任务标识，提供清理钩子。

## 5. 前端统一放行原则

- 后端详情/列表接口新增可用性字段（如 `resumableSessionId`、`available`、`hasResult`），前端据此决定能否进入；状态字段降级为「提示/进度」。
- 涉及页面：`usePaperAnalysis.ts`、`InterviewPage.tsx`、`VoiceInterviewEvaluationPage.tsx`、`KnowledgeBaseInterviewLandingPage.tsx` 等。
- 防脏数据：放行前校验产物完整性（如会话题目数 == 试卷题数、评估有内容）。

## 6. 数据清理与迁移

- 上线唯一约束/幂等前，先清理既有重复：`paper 7` 目前有两份会话（`03bf9241bfeb4a21`、`126b13e350544e09`），保留一份，把 `paper_analyses` 指向它并标完成。
- 检查 `practice_answers`、`paper_analyses`、`oral_practice_evaluations`、`vector_store` 是否已有历史重复/残留，按迁移脚本处理。

## 7. 回归与验证

- 静态：编译 + 单测（各消费者/调度器）。
- 故障注入：在每条链路的「产物写入后、标完成前」强制 kill worker，验证「重启后对账补齐、不重复生成」。
- 并发：同一任务双 worker/重投，验证 `attemptId` 条件更新只允许一个生效。
- 前端：状态未完成但产物可用时能进入；无产物时不误放行。
- 全量：GitHub CI 前后端 + 本地真实 RAG eval（主评测门禁，低内存单 JVM）。

## 8. 建议落地顺序

1. 先落地 C（本次复现点）+ 通用基础设施（对账钩子、attemptId 条件更新）。
2. 再修 A、B、H（对象/向量类残留）。
3. 再修 E、F（评分类）。
4. D、G 已较稳，按需小补。
5. 前端统一放行 + 数据清理迁移 + 全量回归。

## 9. 已确认的裁决（2026-12-03）

### 9.1 切题会话的「任务级归属」与完整性证明

- 引入「逻辑切题任务 ID」`analysis_task_id`（UUID），放在 `practice_papers`：首次 claim 时生成并写入；恢复重投沿用同一 ID；手动「重新分析」时重新生成新 ID。
- `practice_sessions` 增加独立列 `analysis_task_id`（PAPER 会话写入，正常再练会话为 null），并建部分唯一索引 `(analysis_task_id) WHERE analysis_task_id IS NOT NULL` 保证「同一任务只建一份会话」；**不复用 `request_id`**（那是用户可指定的全局幂等键，不能占用）。
- 归属查找：`practice_sessions.analysis_task_id == practice_papers.analysis_task_id`；不要用 `(resume_id + contentRevision)` 判归属，也不要用 `attemptId`。
- 完整性：`status ∈ (CREATED, IN_PROGRESS, COMPLETED, EVALUATED)`，且 `total_questions == 本次切题题数`，且 `paper_json` 非空。
- 多份择优：有 `practice_answers` 的优先，再按 `created_at` 最早；复用而非新建，已有作答保留。
- **原子收尾**：切题的收尾改成一个事务，在同一事务里写入「会话 + 完整摘要（含 warnings/topics/question_count）+ `practice_papers.analysis_status=COMPLETED`（带 `analysis_task_id`/`attemptId` 校验）」；Redis 会话缓存在事务提交后写，失败可回源数据库。崩溃窗口变为「要么全提交、要么全回滚」，不再产生孤儿会话或缺失摘要。

### 9.2 历史重复会话的迁移策略

- 唯一性用上面 `analysis_task_id` 独立列的部分唯一索引；不建 `(resume_id + contentRevision)` 索引，也不占用 `request_id`。
- 历史会话 `analysis_task_id` 为空或未绑定 task，归属不明 → 只做 dry-run 报告，**不自动删除答案、不自动标完成**，交人工裁决。
- paper 7 的两份会话（`03bf9241bfeb4a21`、`126b13e350544e09`）同样只 dry-run 报告，不自动改删。

### 9.3 向量化的完成证明

- 不用「存在正式向量」判断完成。把「删旧正式向量 + 提升新向量 + 更新分块快照 + 写 `vector_status=COMPLETED`」放进同一事务，并在 `knowledge_bases` 加 `vector_job_id` 作为代次令牌。
- 对账规则：`vector_status=PROCESSING` → 清理该知识库非当前 `vector_job_id` 的临时向量，然后重置重跑（正式向量只会在事务内被替换，不会双份）；`vector_status=COMPLETED` → 跳过。
- 迁移：现有 `COMPLETED` 行不动，新列可回填现有 job 或留空。

### 9.4 通用判据

- 所有链路统一：代次令牌（`attemptId` / `jobId` / `taskId` / `contentRevision`）必须与完成状态在同一事务写入；恢复对账只认「该代次令牌 + 产物完整性」，不认「产物是否存在」。

### 9.5 升级过渡边界（旧任务与新任务 ID）

- `analysis_task_id` 在**入队前**生成：新建试卷进入切题、以及手动「重新分析」时，先把新 ID 写入 `practice_papers` 并写进消息 payload，再投递；恢复重投沿用原 ID，不再生成。
- 自动领取与恢复只处理 `analysis_task_id` 非空的任务；旧版在途任务（ID 为空）保持不动，dry-run 报告，人工确认后再明确重试（重试时生成新 ID）。
- 消费者同时校验 payload 中的任务 ID 与数据库中的 `practice_papers.analysis_task_id`，不一致则拒绝执行并报告，避免旧消息误跑新任务。

### 9.6 试卷输入的 input_task_id 与配额边界

- `input_task_id` 在**用户上传时、入队前**生成，写入 `practice_papers` 并放进 payload；自动恢复与手动重试沿用同一 ID；新上传或替换文件才生成新 ID。
- 配额用**持久账本** `input_quota_ledger(owner_id, input_task_id, billing_date)` 并建唯一约束；一个数据库事务里先 `INSERT ... ON CONFLICT DO NOTHING` 该账本行，插入成功才增加当日页数计数，冲突则跳过。同一任务的重试不会重复扣页数。Redis 只做快速缓存，标记丢失/重启/淘汰后回查账本，不重复计费。
- 计费日期取该上传/任务的创建日期（`uploaded_at` 或任务创建时间，按 Asia/Shanghai），不取重试执行日期；跨午夜重试仍记在原上传日。
- 手动重试边界：同一上传的解析重试复用原 `input_task_id`；用户重新上传或替换文件视为新任务，生成新 ID 并重新计配额。
- 页写入保护：写页与更新 `practice_papers` 在同一事务，先 `SELECT ... FOR UPDATE` 并校验 `input_task_id` / `input_attempt_id` 代次；不匹配立即拒绝，旧 worker 不能写当前代次页。
- 旧对象回收（**本次只登记候选并 dry-run，禁止自动删除**）：对象 key 带 `input_task_id + attempt` 命名空间；数据库只引用「当前代次」的 key。sweeper 只输出「未被当前代次引用、且距任务创建超过保留期」的候选清单到报告/日志，不执行删除。
- 自动删除的启用条件（后续单独小项）：具备持久代次封存（tombstone）、发布与删除都用行锁协调、对象键不可复用（每次都生成新键，绝不覆盖）、晚到对象巡检（候选生成后新写入的对象能被再次发现）。四项齐备前不启用自动删除。
- 旧版空 `input_task_id` 的在途任务只 dry-run 报告，不自动重跑、不自动扣配额。

### 9.7 语音评估（voice evaluate）的代次与空结果边界

- 语音评估增加执行代次 `attempt_id`：结果写入与 `evaluate_status=COMPLETED` 放同一行锁事务，防止旧任务覆盖新任务。
- 超时兜底 `cleanupStaleSessions` 只把「没有同代次完整结果」的 `PROCESSING` 标 `FAILED`；已有同代次完整结果则标 `COMPLETED`。
- 历史兼容：无代次的旧结果视为旧版已完成结果，保留并报告，不自动覆盖；新写入一律带代次。
- 空对话评估不算可用结果：对账/超时不把空结果当完成，标 `FAILED` 并提示重试。

### 9.8 公共存储接口（协调者负责）

- `FileStorageService` 新增带 `taskId` / `attemptId` 的页图上传与 key 生成重载：`uploadPageImage(paperId, pageNo, taskId, attemptId, jpeg)`、`pageImageKey(paperId, pageNo, taskId, attemptId)`；key 形如 `papers/{paperId}/pages/{taskId}/{attemptId}/{pageNo}-{suffix}.jpg`。
- 原 `uploadPageImage(paperId, pageNo, jpeg)` 与 `pageImageKey(paperId, pageNo)` 保持不变，识别与人工删除路径继续使用旧接口。
- 输入专用路径改走新接口，并停止在输入路径直接删除旧对象（改为只登记候选、dry-run）。

### 9.9 面试评分与错题事件（2026-12-03）
- 报告写入、逐题评分、错题更新、完成状态四者放在同一短事务内，写前用行锁校验 `attempt`，旧任务不能覆盖新报告。
- 错题事件只作去重标记，不承载对错历史；重评分不删除任何事件或用户数据。同一 `attempt` 重放不得重复累计；跨 `attempt` 的重复计入另立账本规则再补。
- 历史半成品保留，只 dry-run 报告，人工对账后处理，不自动删除或标完成。

### 9.10 语音评估历史版本（2026-12-03）
- 按 `session_id + attempt_id` 新增评估版本表，每次重评 insert 新行，不 upsert 覆盖旧结果。
- 读取规则：以当前 `attempt`（最新完成）为展示结果，历史版本只读保留。
- 旧无 `attempt` 的历史结果迁移为一行、`attempt` 留空并报告，不覆盖。
- 完成状态更新带 `attempt` 条件；重评遇已有历史结果时直接写新版本，不阻止重评。