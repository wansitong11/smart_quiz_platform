# JavaGuide AI 面试复习清单

2026-11-25 · 以 Java 后端面试、用 Smart Quiz Platform 讲 AI 应用项目为目标。优先级根据本项目和岗位方向判断，面试前再按 JD 调整。项目描述以当前仓库源码和已有验证报告为依据，线上配置和真实模型效果以现场为准。

## 一、JavaGuide 怎么读

| 优先级 | 把哪些知识学到什么程度 | 阅读入口 |
| --- | --- | --- |
| P0 | **RAG 基础、文档切分、检索优化、评测。** 能画出入库与问答两条链路，解释 chunk 大小、Embedding、TopK、相似分数、元数据过滤、补邻、重排各自解决什么问题。会判断错答发生在解析、召回、选证据还是生成。 | [RAG 基础](https://javaguide.cn/ai/rag/rag-basis.html) · [文档处理](https://javaguide.cn/ai/rag/rag-document-processing.html) · [检索优化](https://javaguide.cn/ai/rag/rag-optimization.html) · [RAG 面试题](https://javaguide.cn/ai/interview-questions/rag-interview-questions.html) |
| P0 | **Spring AI、结构化输出、工具调用、记忆。** 能解释 `ChatClient`、Advisor、工具参数与服务端上下文、消息窗口、SSE 各在什么位置。能区分输出能解析、业务字段合法、结论正确这三个层次。 | [Spring AI 应用实践](https://javaguide.cn/ai/framework/spring-ai.html) · [结构化输出与工具调用](https://javaguide.cn/ai/llm-basis/structured-output-function-calling.html) · [Agent 记忆](https://javaguide.cn/ai/agent/agent-memory.html) |
| P0 | **大模型调用工程与系统设计。** Token、上下文窗口、输出上限和采样会怎样影响质量、延迟与成本。能说清整体超时、429、重试预算、限流、并发、流式取消，以及日志怎样定位单次请求。 | [LLM 运行机制](https://javaguide.cn/ai/llm-basis/llm-operation-mechanism.html) · [API 调用工程](https://javaguide.cn/ai/llm-basis/llm-api-engineering.html) · [系统设计面试题](https://javaguide.cn/ai/interview-questions/ai-system-design-interview-questions.html) |
| P1 | **向量数据库与模型选型。** 解释为什么当前用 PostgreSQL + pgvector，理解余弦距离、HNSW 近似召回、过滤后可能不足 K、切换 Embedding 通常要重建向量。会区分 Embedding 召回与 Reranker 对候选二次排序。 | [向量索引与数据库](https://javaguide.cn/ai/rag/rag-vector-store.html) · [Embedding 与 Reranker](https://javaguide.cn/ai/rag/embedding-reranker.html) |
| P1 | **上下文工程、Agent 与安全。** 学会分配历史、证据、工具结果和输出的预算，解释工具最小权限、资料内容的提示注入风险，以及固定业务流程和模型自主选工具各适合什么情况。Prompt 工程优先学输出约束、证据规则和失败样本回归。 | [上下文工程](https://javaguide.cn/ai/agent/context-engineering.html) · [Agent 核心概念](https://javaguide.cn/ai/agent/agent-basis.html) · [安全实战](https://javaguide.cn/ai/system-design/llm-security.html) |
| P1 | **知识库更新、可观测性和评测。** 能解释重建向量时如何隔离半成品，用什么指标定位召回与生成质量。延迟准备首个片段和全程两种口径，成本按功能、模型、Token 拆分。 | [知识库更新](https://javaguide.cn/ai/rag/rag-knowledge-update.html) · [RAG 评测](https://javaguide.cn/ai/rag/rag-evaluation.html) · [可观测性](https://javaguide.cn/ai/system-design/ai-observability.html) |
| P2 | **按 JD 选读。** MCP、Skills、Harness、Loop、Graph、多 Agent、GraphRAG、实时语音、独立模型网关，以及 Transformer 数学推导与训练细节。AI 应用岗若点名 MCP 或 Agent 编排，再升级相应专题。 | [Agent 专题](https://javaguide.cn/ai/agent/) · [系统设计专题](https://javaguide.cn/ai/system-design/) · [项目面试实战](https://javaguide.cn/ai/interview-questions/agent-project-interview-guide.html) |

准备顺序：先用 [AI 应用开发面试指南](https://javaguide.cn/ai/interview-questions/ai-interview-guide.html) 自测，再按 RAG → Spring AI 和结构化输出 → 调用治理和评测补齐。每读一块，回到项目画一次实际调用链，讲出一个设计取舍和一个失败样本。

## 二、项目高频追问与答题要点

### 1. 用户上传一份扫描 PDF 后，什么时候可以拿它问答？

先上传到对象存储并记录待处理状态，随后 Redis Stream 消费者领取向量化任务。解析时逐页区分可信文字层和需要识图的页，再按章节切块，保留资料 ID、章节、块序号等元数据，批量写入向量。向量先挂在任务级标识下，完成后由持久化层按当前尝试提交为正式资料向量。追问多半会落在切块为什么保留标题、重向量化怎样避免读到半成品、同维度的不同 Embedding 为什么也需要重建。出处：[上传与入队](../../app/src/main/java/interview/guide/modules/knowledgebase/service/KnowledgeBaseUploadService.java#L56) · [内容抽取](../../app/src/main/java/interview/guide/modules/knowledgebase/service/KnowledgeBaseContentExtractor.java#L45) · [分块与向量写入](../../app/src/main/java/interview/guide/modules/knowledgebase/service/KnowledgeBaseVectorService.java#L127) · [向量发布](../../app/src/main/java/interview/guide/modules/knowledgebase/service/KnowledgeBasePersistenceService.java#L85)

### 2. 一次资料问答怎么检索？所有资料一搜会不会只命中一份？

先解析当前用户可读的范围，支持全部可读资料、按分类、指定资料。默认先检索改写后的问题，未有效命中再查原问。本地配置采用 pgvector、1024 维 Embedding、余弦距离和 HNSW。限定资料范围后做向量召回，多取一批候选，对已进入候选集的资料做条数保底，剩余按分数补齐 TopK。章节补邻能找回被切开的定义或例子，也会增加 Token 和噪声。保底策略只能覆盖已召回的资料。讲 BM25、混合检索和专用 Reranker 时，将它们作为可评估的扩展。出处：[范围解析](../../app/src/main/java/interview/guide/modules/knowledgebase/service/scope/RagScopeService.java#L33) · [改写回退](../../app/src/main/java/interview/guide/modules/knowledgebase/service/KnowledgeBaseQueryService.java#L1232) · [资料配额](../../app/src/main/java/interview/guide/modules/knowledgebase/service/KnowledgeBaseQueryService.java#L1349) · [补邻](../../app/src/main/java/interview/guide/modules/knowledgebase/service/RagContextAssembler.java#L80) · [向量配置](../../app/src/main/resources/application.yml#L101) · [pgvector 官方](https://github.com/pgvector/pgvector)

### 3. 模型能自己选检索工具，那它能改资料范围吗？历史存在哪？

问答路径先预检索，再允许模型按工具描述选择检索资料或查询会话历史。模型提出工具名和业务参数，Java 服务执行工具，会话和资料范围由服务端通过 `ToolContext` 注入。`ChatMemory` 从业务消息表取近期消息，提供当前调用的上下文窗口，完整聊天记录由业务服务持久化。面试可以接着解释用户切换范围、历史里残留旧资料、提示注入时为什么仍要在服务端校验。出处：[问答与注入](../../app/src/main/java/interview/guide/modules/knowledgebase/service/KnowledgeBaseQueryService.java#L632) · [检索工具](../../app/src/main/java/interview/guide/modules/knowledgebase/service/tool/RagKnowledgeSearchTool.java#L35) · [记忆适配](../../app/src/main/java/interview/guide/modules/knowledgebase/repository/RagChatMemoryRepository.java#L51) · [Spring AI Tool Calling](https://docs.spring.io/spring-ai/reference/api/tools.html) · [Spring AI Chat Memory](https://docs.spring.io/spring-ai/reference/api/chat-memory.html)

### 4. 资料问答答错或引错出处，你怎么定位和验收？

先看原文是否入库、权限范围和改写后的检索词是否正确、正确原文有没有进 TopK，再核对传给模型的实际上下文、最终引用和答案。没召回优先排查解析、切块和召回。召回却引错，重点查补邻、证据选择及生成协议。项目有 `Hit@K`、`MRR`、`EvidenceRecall@K` 和拒答相关指标。练习时用独立问题集覆盖直接命中、多证据、无答案、容易混淆的资料，再记录引用正确率、首段延迟和成本。仓库有可选的“补邻 → 短模型筛选证据 → 流式回答 → 校验引用编号”路径，配置默认关闭。编号有效只证明它指向本轮允许引用的证据，逐句是否有原文支持需要另评。历史验证记录有 6/6 学科来源正确、5/6 引用协议通过，样本规模与启用状态都应如实交代。出处：[评测指标](../../app/src/test/java/interview/guide/rag/RagEvalMetrics.java#L44) · [证据复核](../../app/src/main/java/interview/guide/modules/knowledgebase/service/RagEvidenceReviewService.java#L57) · [默认开关](../../app/src/main/resources/application.yml#L432) · [实现验证报告](../design/RAG轻量复核与流式引用-实现验证报告.md#L98)

### 5. 扫描试卷为什么把识图、切题、判分分开？

可信文字层直接用，扫描页按页识图，先得到可校对文本和图形资源。切题时让模型标注块类型与起止行号，后端按原始行切片建题树，有助于保留原题和定位漏题。答案键在导入阶段准备，优先用人工、官方和结构显式答案，缺失时让 AI 补。能确定答案的客观题交给代码判分，主观题按评分标准交给模型，必要时标记人工复核。最值得准备的反例是两次模型调用输出相同错答案，规则仍会稳定判错。只有冲突题才进第三次推理裁决，节省成本的同时留下假共识的边界。出处：[识图](../../app/src/main/java/interview/guide/modules/resume/service/PaperPageVisionRecognizer.java#L78) · [行号解析与建树](../../app/src/main/java/interview/guide/modules/resume/service/PaperStructureService.java#L720) · [答案键冲突处理](../../app/src/main/java/interview/guide/modules/resume/service/AnswerKeyPreparationService.java#L1021) · [判分分流](../../app/src/main/java/interview/guide/modules/interview/service/AnswerEvaluationService.java#L58) · [假共识问题](../待优化事项.md#L33)

### 6. 模型生成的 JSON 截断、题号缺失、429 分别怎么处理？

回答时依次区分调用能否完成、JSON 能否解析、字段满足格式后能否通过业务校验。截断时缩小批次或减少单次输出，题号缺失则定位缺失项并在预算内补偿，429 优先参考 `Retry-After` 再退避。项目关闭 SDK 内部重试，由上层控制整体调用超时、结构化重试次数与视觉调用预算。准备举例说明重复重试怎样放大排队和费用，以及字段完全符合输出约定却填了错误答案时如何检测。出处：[结构化重试](../../app/src/main/java/interview/guide/common/ai/StructuredOutputInvoker.java#L319) · [429 退避](../../app/src/main/java/interview/guide/common/ai/StructuredOutputInvoker.java#L414) · [HTTP 客户端配置](../../app/src/main/java/interview/guide/common/ai/ApiPathResolver.java#L33) · [视觉截断处理](../../app/src/main/java/interview/guide/modules/resume/service/PaperPageVisionRecognizer.java#L167)

### 7. Redis Stream 重复投递、进程崩溃或旧任务迟到，怎么办？

从三个时间点回答：消息读出但未确认，任务处理中进程挂掉，旧 worker 恢复后又提交结果。说明消息确认和 pending 的含义，再用试卷切题举例：数据库条件更新决定谁能领取，心跳支持识别卡死任务，最终写入校验本次 `attemptId`，过期 worker 无法覆盖当前结果。有界 worker 限制在途任务量。追问 PostgreSQL 已写但 Redis 未入队时，按具体入口解释恢复或补偿，进一步方案可以讨论 transactional outbox。出处：[通用消费者](../../app/src/main/java/interview/guide/common/async/AbstractStreamConsumer.java#L148) · [条件领取](../../app/src/main/java/interview/guide/modules/resume/listener/PaperExtractionStreamConsumer.java#L176) · [心跳与结果提交](../../app/src/main/java/interview/guide/modules/resume/listener/PaperExtractionStreamConsumer.java#L357) · [Redis Streams 官方](https://redis.io/docs/latest/develop/data-types/streams/)

### 8. 怎么限制并发调用造成的费用？限流、并发和预算什么区别？

RPM 管每分钟请求量，TPM 管每分钟 Token 量，并发限制同一时刻在途的调用数，月度配额限制用户长期消耗。项目对受限用户按业务操作预估预占，单次模型调用记 Token 和成本，结束后撤销预占、按记录成本结算。练习如何回答流取消、上游未返回 usage、已调用但业务失败，以及预估低于实际时会怎样。可以把“免费用户走低成本模型”作为路由取舍，把调用账本作为可核对的成本证据。出处：[使用量闸门](../../app/src/main/java/interview/guide/modules/aicost/service/AiUsageGate.java#L46) · [实际用量记录](../../app/src/main/java/interview/guide/modules/aicost/service/AiCallRecorder.java#L330) · [预占](../../app/src/main/java/interview/guide/modules/aicost/service/AiBudgetService.java#L91) · [结算](../../app/src/main/java/interview/guide/modules/aicost/service/AiBudgetService.java#L198)

## 三、项目怎么讲

如果只选两个故事，优先准备**扫描试卷识别与批改**、**RAG 引错资料的定位与验证**。第一个能展开识图、结构化输出、异步任务、判分和失败补偿。第二个能讲出权限范围、召回、生成和评测。Java 后端岗再准备一个 Redis Stream 或 AI 调用治理问题作为深入追问。

**开场参考**

> 这是一个基于开源项目改造的个人备考平台。用户上传试卷后，系统按页识别，按原文行号建题树，再把客观题交给规则判分，主观题按评分标准用模型辅助批改。另一条链路把用户资料按章节向量化，在可读资料范围内检索并流式回答。我可以重点讲一个识图或判分失败样本，以及我是怎么定位和验证的。

最后一句按实际贡献替换。把上游已有能力、自己参与的改造、自己有证据的验证结果分别准备。每个故事按「具体错误 → 定位依据 → 方案取舍 → 怎么验证 → 还存在什么边界」练到 90 秒。带项目数据时同时说明样本数、模型版本、统计口径与当前启用状态。
