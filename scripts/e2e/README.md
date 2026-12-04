# 异步恢复 E2E（共享隔离入口）

## 这是什么

`scripts/verify-recovery-e2e.sh` 是异步任务链路的**进程级**端到端验收入口：
它真的把应用跑起来，真的 `kill -9` 掉进程，再真的重启一次，验证恢复调度器接管、
消费者重连、不产生重复副作用。

和已有的 `AsyncRecoveryFaultPostgresIntegrationTest` 互补：那个测试在**进程内**注入
故障（mock 掉 JdbcTemplate / 存储），证明"发布边界失败会回滚"；这个脚本证明
"进程真的被杀之后，系统能自己恢复"。

## 隔离边界

| 项目 | 值 |
| --- | --- |
| PostgreSQL | 容器端口 5433，库 `smart_quiz_e2e`，用户 `e2e` |
| Redis | 容器端口 6380，库 index 3 |
| 对象存储 | 宿主端口 9001，桶 `smart-quiz-e2e`（S3Mock） |
| 应用端口 | 18080 |
| 模型黑洞端口 | 18999（本地脚本 `llm_blackhole.py`，不联外网） |

脚本启动后先自检：当前数据库必须是 `smart_quiz_e2e`、容器里不能出现共享库
`smart_quiz`、Redis 0 号库不能被写入、隔离桶必须可访问。任何一项不满足直接失败。
应用侧配置全部写在 `application-e2e.yml`，所有模型 Provider 的 base-url 都被改写成本地
黑洞端口，**CI 内没有任何一次请求允许出网**。

## 验的是什么

1. **原文件上传恢复**：对象已在存储里、数据库停在 `UPLOAD_PREPARING`（上传完成但没来得及
   标记就被杀）→ 恢复调度器接管、校验对象、补投输入任务 → 整条链路只发布一份页面。
2. **在途被杀**：切题任务已被消费者领取、模型调用挂起时 `kill -9` 应用 →
   重启后恢复调度器回收旧执行权并重跑 → 不产生重复会话、不残留孤儿会话。
3. **重启幂等**：再次重启后页面数、会话数、候选对象数、恢复次数都不变。

## 明确不验什么

CI 内没有真实模型，模型地址指向本地黑洞端口，所以被杀的切题任务最终会以
"模型不可用"收敛到 `FAILED`。这里校验的是**被杀 → 恢复 → 不重复**，
不是"模型答得对"。切题内容正确性由集成测试与人工验收负责。

## 怎么跑

```bash
./gradlew :app:bootJar --no-daemon
bash scripts/verify-recovery-e2e.sh
```

脚本需要本地已经具备：独占的 PostgreSQL（5433/smart_quiz_e2e）、Redis（6380，index 3）、
S3 兼容存储（9001/smart-quiz-e2e）。CI 里由 `.github/workflows/ci-recovery-e2e.yml` 拉起。
