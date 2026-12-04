# Item 22 发布与配额切换 Checklist（Draft PR #7）

> 状态：**WIP / DO NOT DEPLOY**。本清单是放行前的强制核对项，不是部署许可。
> 当前 PR #7 仍为 Draft，含大量 `WIP DO NOT DEPLOY` 提交；`input_quota_cutover.active` 迁移默认 `FALSE`（fail-closed）。
> **本工作代理不自行操作生产**：以下所有生产动作都需 owner 单独授权后由授权人执行。

## 一、放行前置（代码与 CI，已收口到 `a821938`）

- [x] item22 终审与复审阻塞修复已合入 PR #7 提交 `a821938`：向量化接管清理护栏与行锁校验、历史已完成试卷只读兼容（含 `COMPLETED`/`EVALUATED` 详情与入口契约一致）、人工核对下同版本已答草稿可续答前后端契约一致（含 `ResumeDetailPage` 与 `AnalysisPanel`）、会话素材读取空用户判空。
- [x] PR #7 常规 CI（`CI` workflow，Run `47344669033`，头提交 `a821938`）全绿：
      - `Backend tests`（job `145081125571`）：`BUILD SUCCESSFUL in 1m 28s`；
      - `RAG PostgreSQL integration`（job `145081125976`）：`total=5 skipped=0 executed=5`（`rag_it`）；
      - `Frontend tests and build`（job `145081126309`）：6 组 Node 单测 23 pass、`paper-analysis test cases: passed=7 skipped=0 failed=0`、`pnpm run build` 通过、Playwright 批量上传 `16 passed, 1 flaky`（`resume-upload.spec.ts:176` 重试通过）、语音 WebSocket 既有 `5 skipped`。
- [x] PR #7 隔离 PostgreSQL CI（`CI PostgreSQL integration` workflow，Run `47344669188` / job `145081279846`，头提交 `a821938`）全绿：`postgres test cases: total=37 skipped=0 executed=37`（`smart_quiz_it`，已断言 `executed > 0 && skipped == 0`），含 `LegacyPaperAttemptPostgresIntegrationTest` 10 例逐条 `PASSED`。
- [x] 本轮新增/修改的隔离用例与共享 CI 门禁已在 CI 真实跑过并回填 `docs/verification/item-22-2026-12-04.md`：
      - `AsyncRecoveryFaultPostgresIntegrationTest`（16 项）与 `AsyncRecoveryWorkerKillPostgresIntegrationTest`（8 项）；
      - `LegacyPaperAttemptPostgresIntegrationTest`（10 项）；
      - `KnowledgeBasePersistencePgIntegrationTest`（`rag_it` 5 项：跨表回滚、提交清理、双线程 `FOR UPDATE` 行锁争用、`updateVectorStatusToPending` 锁行拒 `PROCESSING`/重置、`activateVectorJobAndUpdateSnapshot` 保存失败回滚与晋升）；
      - 前端 `test:paper-analysis`（7 项，TAP 排除 `# SKIP`/`# TODO` 断言）。
- [x] 迭代失败已清账：`b16901d` 期间 `KnowledgeBasePersistencePgIntegrationTest:225` 与 `PaperAttemptServiceTest:91` 测试桩问题已分别于 `831d7a3` / `a821938` 修复并全套复跑通过；当前头提交无新增失败或跳过。

## 二、WIP / Draft 与 PR 拓扑收口（待决策）

- [ ] 清理或明确保留 `WIP DO NOT DEPLOY` 提交前缀的策略（squash / reword / 保留历史由 owner 决定）。
- [ ] PR #7 由 Draft 转正式（Ready for review）前，确认标题、描述与最终验证文档一致。
- [ ] PR #10（独立 `bootJar` E2E）当前仍为 Draft 且 `baseRefOid` 滞留于 `a5d9e1c`：需决定将其 rebase 至 PR #7 最终头重跑或按「PR #7 先合 `main`，PR #10 rebase `main` 重跑后再合」的顺序收口（并关闭已零差合入 PR #7 的 Draft PR #8 / #9）。

## 三、配额切换（默认关闭，强制 runbook）

`input_quota_cutover.active` 默认 `FALSE`：上线后在完成切换前，**所有含视觉页的试卷上传（图片/扫描 PDF）都会被拒绝**
（`"上传额度基线尚未确认，请稍后重试"`），原始上传保留可重试。纯文本上传不受影响。切换顺序见
`docs/design/试卷输入配额切换方案.md`，要点：

1. [ ] 暂停所有上传入口与旧版输入消费者，确认无在途任务、重投或其他实例；无法确认则停止切换。
2. [ ] 只读导出 Redis 当前有效的各用户/上海日期/已用页数，保留时间、来源、键剩余生命周期与核验记录；
       不能证明完整的日期与历史任务列入人工清单，不自动重试或计费。
3. [ ] **owner 单独授权后**，按用户和日期导入 `input_quota_days` 基线；同一受控切换事务核对已有行，
       相同基线可重复执行，不一致中止，不覆盖已有账本。
4. [ ] 确认所有旧实例停用、账本与导出核对一致后，设置 `input_quota_cutover.baseline_date` 为已核验切换日期并启用
       （`active=TRUE`）；较早日期任务仍拒绝自动计费。
5. [ ] 启动新版消费者并恢复上传；新任务计费日期创建时按上海时区固定，重复计费由唯一键 + 日额度行锁约束。
6. [ ] 回滚预案：先重新暂停上传及所有消费者，只读导出新账本并核对新旧增量；保留新账本与导出，
       单独授权后再制定旧系统恢复方案；不得让新旧计费并行，也不删除账本。

## 四、生产只读核对与端到端回归（授权后执行）

- [ ] 目标库执行只读核查 SQL（`docs/design/异步恢复历史数据只读核查.sql`），确认历史无任务 ID / 无代次记录（含存量多会话 legacy 卷、历史扫描卷 `recognition_task_id IS NULL` 与无代次语音评估）影响范围并由 owner 确认。
- [ ] 历史已完成试卷（`analysis_task_id IS NULL`）抽样打开：核对通过未交卷者能看摘要并开始作答；已交卷者保留摘要且禁止再练；核对不通过者显示人工核对提示（不显示零题、不自动重跑、保留已有同版本草稿续答）。
- [ ] 历史扫描卷（`recognition_task_id IS NULL`）抽样：`retryPage` / `retryRecognition` 仍拒绝人工核对提示，
      不修改旧素材、不自动重跑。
- [ ] **图片 / 扫描 PDF 端到端回归**（授权、配额切换完成后）：上传 → 识别 → 切题 → 作答 → 批改全链路走通，
      图片与扫描 PDF 两类都覆盖；失败路径按 runbook 处置。
- [ ] RAG eval 基线门禁（方案 §7）按授权执行并记录。

## 五、未决与边界

- 共享 CI（`.github/workflows/ci.yml` 与 `.github/workflows/ci-postgres.yml`）已实际接通 `rag-postgres`（`5/5`）、`test:paper-analysis`（`7/7`）与 `skipped == 0` 门禁，但常规 CI 中 Playwright 批量上传偶发 flaky（`a821938` 为 `16 passed, 1 flaky`）、语音 WebSocket 仍 `5 skipped`（0 执行）、`AiRateLimitThrottleTest` 全量并行抖动记于 `docs/待优化事项.md` §5。
- 完整 `bootJar` + `@Scheduled` 进程级 E2E（PR #10 `8d6e2e5b`，基于旧基线 `a5d9e1c`）目前仅覆盖局部纯文本 A、黑洞 `FAILED` C 与 SQL 注入 + 黑洞 `FAILED` H；仍缺 Link B/D/E/F/G、Link A 视觉配额强杀、Link C/H `COMPLETED` 路径及 legacy 历史卷完整 HTTP/前端 E2E，需由 owner 确认是否补充或签字接受当前边界。
- 本清单全部完成并经 owner 确认后，才可讨论合并与部署；本清单本身不构成合并授权。
