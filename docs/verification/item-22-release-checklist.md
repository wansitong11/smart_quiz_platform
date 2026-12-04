# Item 22 发布与配额切换 Checklist（Draft PR #7）

> 状态：**WIP / DO NOT DEPLOY**。本清单是放行前的强制核对项，不是部署许可。
> 当前 PR #7 仍为 Draft，含大量 `WIP DO NOT DEPLOY` 提交；`input_quota_cutover.active` 迁移默认 `FALSE`（fail-closed）。
> **本工作代理不自行操作生产**：以下所有生产动作都需 owner 单独授权后由授权人执行。

## 一、放行前置（代码与 CI）

- [ ] item22 终审三项修复已合入 PR #7 头提交：向量化接管清理护栏（P1-1）、历史已完成试卷只读兼容（P1-2）、
      会话素材读取空用户判空（P2-2）。
- [x] PR #7 常规 CI（`CI` workflow）在头提交 `bd69d05` 全绿：后端 `:app:test`、前端 6 组 Node 单测 + `pnpm build`、
      浏览器批量上传与语音连接。
- [x] PR #7 隔离 PostgreSQL CI（`CI PostgreSQL integration` workflow）在头提交 `bd69d05` 全绿，
      隔离任务实际执行 27 项、0 跳过（证据见 `item-22-2026-12-04.md` 本轮 CI 证据节）。
- [ ] 本轮新增/修改的隔离用例已在 CI 真实跑过并回填 `docs/verification/item-22-2026-12-04.md`：
      - `AsyncRecoveryFaultPostgresIntegrationTest`（含 H3 向量竞态、legacy 正例 + 五反例、历史扫描卷重试拒绝）；
      - `KnowledgeBasePersistencePgIntegrationTest`（登记事务清理回滚）；
      - 前端 `paperAnalysisAvailability` 单测（需在 CI 前端作业接入 `test:paper-analysis` 脚本后回填，见下）。
- [x] 失败清单已处置：`78e66f8` 隔离 CI 的 1 项 H3 断言污染已在 `bd69d05` 修复并复验；头提交无新增失败/跳过。

## 二、WIP / Draft 收口

- [ ] 清理或明确保留 `WIP DO NOT DEPLOY` 提交前缀的策略（squash / reword / 保留历史由 owner 决定）。
- [ ] PR #7 由 Draft 转正式（Ready for review）前，确认标题、描述与验证文档一致。
- [ ] PR #10（独立 E2E）与 PR #7 的合入顺序已明确（PR #10 base 为 PR #7 头提交）。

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

- [ ] 目标库执行只读核查 SQL（`docs/design/异步恢复历史数据只读核查.sql`），确认历史无任务 ID / 无代次记录范围。
- [ ] 历史已完成试卷（`analysis_task_id IS NULL`）抽样打开：核对通过者能看摘要并开始作答，
      核对不通过者显示人工核对提示且不显示零题、不自动重跑。
- [ ] 历史扫描卷（`recognition_task_id IS NULL`）抽样：`retryPage` / `retryRecognition` 仍拒绝人工核对提示，
      不修改旧素材、不自动重跑。
- [ ] **图片 / 扫描 PDF 端到端回归**（授权、配额切换完成后）：上传 → 识别 → 切题 → 作答 → 批改全链路走通，
      图片与扫描 PDF 两类都覆盖；失败路径按 runbook 处置。
- [ ] RAG eval 基线门禁（方案 §7）按授权执行并记录。

## 五、未决与边界

- 前端 `test:paper-analysis` 脚本已加入 `frontend/package.json`，但**共享 CI 配置（`.github/workflows/ci.yml`）未改**：
  需要协调者决定是否把该脚本接入前端 CI 作业，本工作代理不擅自修改共享 CI。
- 完整 bootJar 进程级 E2E（Link B/D/E/F/G、Link A 视觉配额强杀、Link C/H 走通至 COMPLETED）仍缺，
  现有隔离测试不能替代（见 `item22-final-review.md` §5）。
- 本清单全部完成并经 owner 确认后，才可讨论合并与部署；本清单本身不构成合并授权。
