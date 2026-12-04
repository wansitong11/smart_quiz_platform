# Item 22 隔离 CI 验证记录（PR #7，`8c76742` 阶段归档）

> **归档说明**：本文档仅保留旧 head `8c76742` 阶段的验证记录；最新收口证据（头提交 `a821938`，含双线程 PG `FOR UPDATE` 行锁争用、`updateVectorStatusToPending` 与晋升回滚测试、已交卷 legacy 契约与人工核对草稿对齐及最新 CI Run）见 `docs/verification/item-22-2026-12-04.md` 与 `docs/verification/item-22-release-checklist.md`。

本记录对应旧提交 `8c76742`（Draft PR #7，`wansitong11/harden-async-recovery`），不构成合并/部署授权。所有结论来自隔离 GitHub Actions（`wansitong11/smart_quiz_platform`），未在本地跑服务或共享库。

## 最终 HEAD 与关键 Run

- 最终 HEAD：`8c76742`（PR #7 head，OPEN / draft，base `4dffc11e7`）。
- 全绿 Run（head `8c76742`）：
  - `CI` = Run `47336728005` → **success**：`RAG PostgreSQL integration` / `Backend tests` / `Frontend tests and build` 三 job 全过。
  - `CI PostgreSQL integration` = Run `47336728190` → **success**：`Backend PostgreSQL integration`（smart_quiz_it）。

## 各 job 真实执行数（隔离 PG 断言 executed>0 且 skipped==0）

- RAG PostgreSQL integration（head `8c76742`，job `145053890972`）：`RAG PostgreSQL test cases: total=3 skipped=0 executed=3`。
  覆盖 `KnowledgeBasePersistencePgIntegrationTest` 三用例：登记事务内清理失败整体回滚（值级断言行三字段回到原值 + 清理失败则临时向量不被清掉）、
  登记成功提交 jobId 并清掉同库孤儿临时向量、单线程顺序代次护栏拒绝滞后的旧 worker（后续在 `a821938` 已升级为真实双线程 `FOR UPDATE` 行锁争用并补齐 `updateVectorStatusToPending` 与晋升回滚）。
- Backend PostgreSQL integration（head `8c76742`，job `145054051286`）：`postgres test cases: total=33 skipped=0 executed=33`。
  含新增 `LegacyPaperAttemptPostgresIntegrationTest` 六用例全 PASSED：唯一未答 CREATED 会话复用原 sessionId（数量仍 1、恢复计数不变、不回填身份）、
  已答 IN_PROGRESS 连续调用幂等、两会话拒绝、零会话拒绝、代次不一致提示版本已变更、再练入口拒绝。
- Backend tests / Frontend tests and build（head `8c76742`）：均 success；前端 `test:paper-analysis` 以 `--test-reporter=tap` 输出，`ok N` 计数 = 7。

## 交付期间的迭代 Run（失败根因均已修复，仅留证据）

- head `8798c85`：CI 失败（RAG 连接用 postgres 用户 + Flyway 自动跑；前端 TAP 计数 0；PaperAttemptServiceTest 2 例失败）。CI-PG success（legacy 六用例过）。
- head `5c5de19`：Backend + Frontend 转 success；RAG 仍失败（隔离上下文缺 Redis 排除 → Redisson 建连失败）。CI-PG success。
- head `ac31925`：RAG 上下文可启动，回滚用例临时向量断言写错（物理不可能）。
- head `8c76742`：全部转 success。

## 本轮改动摘要（commit 链，均带 WIP DO NOT DEPLOY 前缀）

- `8798c85`：`PaperAttemptService` legacy 复用/硬拒绝/版本护栏 + `ReviewOutcome` 加 paperContentRevision；
  新增 `LegacyPaperAttemptPostgresIntegrationTest`（smart_quiz_it）；重写 `KnowledgeBasePersistencePgIntegrationTest`（rag_it）；前端 P2-2 文案/续答/重复报错修复 + 单测。
- `1b5e645`：RAG 测试改用系统属性覆盖 datasource（系统属性优先级高于 application.yml，避免回退 postgres/自动 Flyway）；`test:paper-analysis` 加 `--test-reporter=tap`。
- `5c5de19`：恢复当前任务无答案草稿复用（`findResumableSession(..., false)`）；把"版本已变更"护栏收敛到 legacy（当前任务由 review + expectedRevision 负责）。
- `ac31925`：RAG 测试排除 Redisson/Redis/PgVector 自动配置（rag-postgres CI 无 Redis）。
- `8c76742`：修正回滚用例临时向量断言为真实语义（清理失败则临时向量保留，行三字段回滚）。

## 共享 CI 说明

`beb1a71`（架构师提交，cherry-pick）只集成 rag-postgres 作业与前端 paper-analysis 步骤；本轮未再改动路由/依赖/共享配置。
`frontend/package.json` 的 `test:paper-analysis` 脚本属项目文件（非共享 CI），按 CI 的 `ok N` 断言契约补 `--test-reporter=tap`。

## 剩余风险 / 未覆盖

- `AiRateLimitThrottleTest` 抖动窗口断言在全量并行回归下偶发超时（隔离重跑稳定通过），与本轮无关，已登记 `docs/待优化事项.md` 第五节。
- 复审报告 P2-3：完整 bootJar + @Scheduled 端到端仍只覆盖 A/C/H 三条链路，B/D/E/F/G 未覆盖；PR #10 尚未合入 PR #7。
- 历史 legacy 试卷完整 HTTP 详情/作答链路仍无 bootJar 级回归（当前为服务内隔离 PG 回归）。