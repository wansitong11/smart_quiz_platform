package interview.guide.modules.knowledgebase.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.repository.VectorRepository;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/**
 * 向量登记与晋升事务的隔离 PostgreSQL 回归：用真实 Flyway 迁移出的 knowledge_bases / vector_store 表，
 * 全部经 Spring 事务代理调用，验证跨表回滚、双线程 FOR UPDATE 行锁争用、手动重向量化锁行拒绝 PROCESSING，
 * 以及晋升事务保存失败回滚与成功提交，且每个用例只清理自己创建的行。
 */
@EnabledIfEnvironmentVariable(named = "RAG_PG_INTEGRATION", matches = "true")
@DisplayName("向量登记与晋升事务的隔离 PG 回归")
class KnowledgeBasePersistencePgIntegrationTest {
  private static ConfigurableApplicationContext context;
  private static JdbcTemplate jdbc;
  private static KnowledgeBaseRepository knowledgeBases;
  private static PlatformTransactionManager transactionManager;
  private static ObjectMapper mapper;
  private static final java.util.List<String> SYSTEM_PROPERTIES_SET = new java.util.ArrayList<>();

  private static void setSystemProperty(String key, String value) {
    System.setProperty(key, value);
    SYSTEM_PROPERTIES_SET.add(key);
  }

  @BeforeAll
  static void startIsolatedRepositories() {
    assertThat(System.getenv("GITHUB_ACTIONS")).isEqualTo("true");
    assertThat(System.getenv("RUNNER_ENVIRONMENT")).isEqualTo("github-hosted");
    assertThat(System.getenv("RAG_PG_URL")).isEqualTo("jdbc:postgresql://localhost:5432/rag_it");
    assertThat(System.getenv("RAG_PG_USER")).isEqualTo("it");
    // 关键覆盖必须走系统属性：SpringApplicationBuilder.properties(...) 是最低优先级 defaultProperties，
    // 会被主 application.yml（datasource 默认 postgres、flyway.enabled=true、dashscope key 占位）反向覆盖，
    // 导致连接用 postgres 用户且触发 Spring Flyway。系统属性优先级高于 application.yml，能保证隔离连 rag_it 且关掉自动 Flyway。
    setSystemProperty("spring.datasource.url", System.getenv("RAG_PG_URL"));
    setSystemProperty("spring.datasource.username", System.getenv("RAG_PG_USER"));
    setSystemProperty("spring.datasource.password", System.getenv("RAG_PG_PASSWORD"));
    setSystemProperty("spring.datasource.driver-class-name", "org.postgresql.Driver");
    setSystemProperty("spring.jpa.hibernate.ddl-auto", "validate");
    setSystemProperty("spring.jpa.open-in-view", "false");
    setSystemProperty("spring.flyway.enabled", "false");
    setSystemProperty("spring.ai.vectorstore.pgvector.initialize-schema", "false");
    // 隔离 RAG CI 没有 Redis/Redisson 服务，且本用例只用 JPA + datasource；排除 Redis 自动配置避免建连。
    setSystemProperty("spring.autoconfigure.exclude",
        "org.redisson.spring.starter.RedissonAutoConfigurationV4,"
            + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
            + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration,"
            + "org.springframework.ai.vectorstore.pgvector.autoconfigure.PgVectorStoreAutoConfiguration");
    setSystemProperty("app.ai.providers.dashscope.api-key", "test-only-key");
    setSystemProperty("app.ai.providers.dashscope-vl.api-key", "test-only-key");
    setSystemProperty("app.ai.providers.dashscope-3.7.api-key", "test-only-key");
    setSystemProperty("app.ai.providers.dashscope-3.7-vl.api-key", "test-only-key");
    setSystemProperty("app.voice-interview.qwen.asr.api-key", "test-only-key");
    setSystemProperty("app.voice-interview.qwen.tts.api-key", "test-only-key");
    // 手动 Flyway 迁移到 rag_it（用户 it）：真实 knowledge_bases / vector_store 表结构。
    org.flywaydb.core.Flyway.configure().dataSource(
        System.getenv("RAG_PG_URL"), System.getenv("RAG_PG_USER"), System.getenv("RAG_PG_PASSWORD"))
        .locations("classpath:db/migration").load().migrate();
    context = new SpringApplicationBuilder(KnowledgeBaseJpaConfig.class)
        .web(WebApplicationType.NONE)
        .run();
    jdbc = context.getBean(JdbcTemplate.class);
    assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("rag_it");
    knowledgeBases = context.getBean(KnowledgeBaseRepository.class);
    transactionManager = context.getBean(PlatformTransactionManager.class);
    mapper = new ObjectMapper();
  }

  @AfterAll
  static void closeRepositories() {
    for (String key : SYSTEM_PROPERTIES_SET) {
      System.clearProperty(key);
    }
    if (context != null) {
      context.close();
    }
  }

  @BeforeEach
  void cleanLeftoverRows() {
    jdbc.update("DELETE FROM vector_store WHERE metadata->>'kb_id' LIKE 'pending:%' "
        + "OR metadata->>'kb_target_id' IN (SELECT id::text FROM knowledge_bases) "
        + "OR metadata->>'kb_id' IN (SELECT id::text FROM knowledge_bases)");
  }

  @Test
  @DisplayName("登记事务内清理写库后抛错整体回滚：knowledge_bases 与 vector_store 均回到原值")
  void registrationRollsBackWhenCleanupFailsInsideTransaction() {
    Long kbId = knowledgeBase(VectorStatus.PROCESSING, "attempt-current", "job-prev");
    try {
      String thisJob = id();
      insertTempVector(kbId, thisJob, "本次任务向量");
      insertTempVector(kbId, "job-prev", "上一任务孤儿");

      // 在同一未提交事务内真实执行 deleteOrphanTempVectors 写库，再抛错验证跨表同事务回滚。
      VectorRepository realVectors = new VectorRepository(jdbc);
      VectorRepository failingVectors = mock(VectorRepository.class, delegatesTo(realVectors));
      AtomicInteger cleanupCalls = new AtomicInteger();
      doAnswer(invocation -> {
        cleanupCalls.incrementAndGet();
        realVectors.deleteOrphanTempVectors(kbId, thisJob);
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
            Long.class, "job-prev")).isZero();
        throw new BusinessException(ErrorCode.KNOWLEDGE_BASE_VECTORIZATION_FAILED, "清理失败注入");
      }).when(failingVectors).deleteOrphanTempVectors(kbId, thisJob);

      var service = transactional(new KnowledgeBasePersistenceService(
          knowledgeBases, failingVectors, mock(KbCategoryService.class), mock(OwnerScope.class),
          mock(KnowledgeBaseAccessService.class)));

      assertThatThrownBy(() -> service.registerVectorJob(kbId, "attempt-current", thisJob))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("清理失败注入");

      assertThat(cleanupCalls.get()).isEqualTo(1);
      Map<String, Object> row = jdbc.queryForMap(
          "SELECT vector_job_id, vector_attempt_id, vector_status FROM knowledge_bases WHERE id = ?", kbId);
      assertThat(row.get("vector_job_id")).isEqualTo("job-prev");
      assertThat(row.get("vector_attempt_id")).isEqualTo("attempt-current");
      assertThat(row.get("vector_status")).isEqualTo("PROCESSING");
      // 跨表回滚后，已执行 SQL 删除的上一任务孤儿与本次任务向量均回到 vector_store。
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, thisJob)).isEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, "job-prev")).isEqualTo(1L);
    } finally {
      cleanupKbAndVectors(kbId);
    }
  }

  @Test
  @DisplayName("登记成功：行锁内校验代次、登记 jobId 并清掉同库孤儿临时向量")
  void registrationCommitsJobIdAndCleansOrphanTempVectors() {
    Long kbId = knowledgeBase(VectorStatus.PROCESSING, "attempt-current", null);
    try {
      String thisJob = id();
      insertTempVector(kbId, "job-old", "被强杀旧任务孤儿");

      var service = transactional(new KnowledgeBasePersistenceService(
          knowledgeBases, new VectorRepository(jdbc), mock(KbCategoryService.class),
          mock(OwnerScope.class), mock(KnowledgeBaseAccessService.class)));

      service.registerVectorJob(kbId, "attempt-current", thisJob);

      Map<String, Object> row = jdbc.queryForMap(
          "SELECT vector_job_id, vector_attempt_id, vector_status FROM knowledge_bases WHERE id = ?", kbId);
      assertThat(row.get("vector_job_id")).isEqualTo(thisJob);
      assertThat(row.get("vector_attempt_id")).isEqualTo("attempt-current");
      assertThat(row.get("vector_status")).isEqualTo("PROCESSING");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, "job-old")).isZero();
    } finally {
      cleanupKbAndVectors(kbId);
    }
  }

  @Test
  @DisplayName("双线程 FOR UPDATE 行锁争用：阻塞并发登记并在锁释放后拒绝失效代次")
  void concurrentForUpdateSerializesRegistrationAndRejectsStaleWorker() throws Exception {
    Long kbId = knowledgeBase(VectorStatus.PROCESSING, "attempt-1", "job-prev");
    insertTempVector(kbId, "job-prev", "上一任务孤儿");
    ThreadPoolExecutor executor = new ThreadPoolExecutor(
        2, 2, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
    CountDownLatch worker1HoldingLock = new CountDownLatch(1);
    CountDownLatch releaseWorker1 = new CountDownLatch(1);
    try {
      VectorRepository realVectors = new VectorRepository(jdbc);
      VectorRepository worker1Vectors = mock(VectorRepository.class, delegatesTo(realVectors));
      doAnswer(invocation -> {
        int deleted = realVectors.deleteOrphanTempVectors(kbId, "job-1");
        worker1HoldingLock.countDown();
        assertThat(releaseWorker1.await(10, TimeUnit.SECONDS)).isTrue();
        return deleted;
      }).when(worker1Vectors).deleteOrphanTempVectors(kbId, "job-1");

      AtomicInteger worker2CleanupCalls = new AtomicInteger();
      VectorRepository worker2Vectors = mock(VectorRepository.class, delegatesTo(realVectors));
      doAnswer(invocation -> {
        worker2CleanupCalls.incrementAndGet();
        return realVectors.deleteOrphanTempVectors(
            invocation.getArgument(0), invocation.getArgument(1));
      }).when(worker2Vectors).deleteOrphanTempVectors(anyLong(), anyString());

      var worker1Service = transactional(new KnowledgeBasePersistenceService(
          knowledgeBases, worker1Vectors, mock(KbCategoryService.class),
          mock(OwnerScope.class), mock(KnowledgeBaseAccessService.class)));
      var worker2Service = transactional(new KnowledgeBasePersistenceService(
          knowledgeBases, worker2Vectors, mock(KbCategoryService.class),
          mock(OwnerScope.class), mock(KnowledgeBaseAccessService.class)));

      Future<?> worker1Future = executor.submit(
          () -> worker1Service.registerVectorJob(kbId, "attempt-1", "job-1"));
      assertThat(worker1HoldingLock.await(10, TimeUnit.SECONDS)).isTrue();

      Future<?> worker2Future = executor.submit(
          () -> worker2Service.registerVectorJob(kbId, "attempt-2", "job-2"));
      awaitRowLockWait(5000);
      assertThat(worker2Future.isDone()).isFalse();

      releaseWorker1.countDown();
      worker1Future.get(10, TimeUnit.SECONDS);

      assertThatThrownBy(() -> worker2Future.get(10, TimeUnit.SECONDS))
          .hasCauseInstanceOf(BusinessException.class)
          .cause()
          .hasMessageContaining("执行权已失效");
      assertThat(worker2CleanupCalls.get()).isZero();

      Map<String, Object> row = jdbc.queryForMap(
          "SELECT vector_job_id, vector_attempt_id, vector_status FROM knowledge_bases WHERE id = ?", kbId);
      assertThat(row.get("vector_job_id")).isEqualTo("job-1");
      assertThat(row.get("vector_attempt_id")).isEqualTo("attempt-1");
      assertThat(row.get("vector_status")).isEqualTo("PROCESSING");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, "job-prev")).isZero();

      // 模拟接管：重置为 PENDING 并由 attempt-2 领取、登记并写新临时向量，滞后 attempt-1 恢复被拒。
      knowledgeBases.findById(kbId).ifPresent(kb -> {
        kb.setVectorStatus(VectorStatus.PENDING);
        kb.setVectorAttemptId(null);
        knowledgeBases.saveAndFlush(kb);
      });
      String job2 = id();
      assertThat(knowledgeBases.tryMarkVectorProcessing(kbId, "attempt-2", LocalDateTime.now())).isEqualTo(1);
      worker2Service.registerVectorJob(kbId, "attempt-2", job2);
      insertTempVector(kbId, job2, "新任务向量");

      assertThatThrownBy(() -> worker2Service.registerVectorJob(kbId, "attempt-1", "job-1-late"))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("执行权已失效");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, job2)).isEqualTo(1L);
      Map<String, Object> afterTakeover = jdbc.queryForMap(
          "SELECT vector_job_id, vector_attempt_id FROM knowledge_bases WHERE id = ?", kbId);
      assertThat(afterTakeover.get("vector_job_id")).isEqualTo(job2);
      assertThat(afterTakeover.get("vector_attempt_id")).isEqualTo("attempt-2");
    } finally {
      releaseWorker1.countDown();
      executor.shutdownNow();
      cleanupKbAndVectors(kbId);
    }
  }

  @Test
  @DisplayName("updateVectorStatusToPending 在 PG 锁行下排队并拒 PROCESSING，FAILED/COMPLETED 可重置为 PENDING")
  void updateVectorStatusToPendingLocksRowRejectsProcessingAndResetsFinished() throws Exception {
    Long kbProcessing = knowledgeBase(VectorStatus.PROCESSING, "attempt-1", "job-prev");
    Long kbFailed = knowledgeBase(VectorStatus.FAILED, "attempt-old", "job-old");
    Long kbCompleted = knowledgeBase(VectorStatus.COMPLETED, "attempt-done", "job-done");
    jdbc.update("UPDATE knowledge_bases SET vector_error = '旧向量错误' WHERE id = ?", kbFailed);

    ThreadPoolExecutor executor = new ThreadPoolExecutor(
        2, 2, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
    CountDownLatch worker1HoldingLock = new CountDownLatch(1);
    CountDownLatch releaseWorker1 = new CountDownLatch(1);
    try {
      VectorRepository realVectors = new VectorRepository(jdbc);
      VectorRepository worker1Vectors = mock(VectorRepository.class, delegatesTo(realVectors));
      doAnswer(invocation -> {
        int deleted = realVectors.deleteOrphanTempVectors(kbProcessing, "job-1");
        worker1HoldingLock.countDown();
        assertThat(releaseWorker1.await(10, TimeUnit.SECONDS)).isTrue();
        return deleted;
      }).when(worker1Vectors).deleteOrphanTempVectors(kbProcessing, "job-1");

      KnowledgeBaseAccessService accessService = mock(KnowledgeBaseAccessService.class);
      when(accessService.requireManageable(anyLong())).thenReturn(new KnowledgeBaseEntity());

      var workerService = transactional(new KnowledgeBasePersistenceService(
          knowledgeBases, worker1Vectors, mock(KbCategoryService.class),
          mock(OwnerScope.class), accessService));
      var resetService = transactional(new KnowledgeBasePersistenceService(
          knowledgeBases, realVectors, mock(KbCategoryService.class),
          mock(OwnerScope.class), accessService));

      Future<?> worker1Future = executor.submit(
          () -> workerService.registerVectorJob(kbProcessing, "attempt-1", "job-1"));
      assertThat(worker1HoldingLock.await(10, TimeUnit.SECONDS)).isTrue();

      Future<?> worker2Future = executor.submit(
          () -> resetService.updateVectorStatusToPending(kbProcessing));
      awaitRowLockWait(5000);
      assertThat(worker2Future.isDone()).isFalse();

      releaseWorker1.countDown();
      worker1Future.get(10, TimeUnit.SECONDS);

      assertThatThrownBy(() -> worker2Future.get(10, TimeUnit.SECONDS))
          .hasCauseInstanceOf(BusinessException.class)
          .cause()
          .hasMessageContaining("正在向量化");

      Map<String, Object> processingRow = jdbc.queryForMap(
          "SELECT vector_status, vector_attempt_id, vector_job_id FROM knowledge_bases WHERE id = ?",
          kbProcessing);
      assertThat(processingRow.get("vector_status")).isEqualTo("PROCESSING");
      assertThat(processingRow.get("vector_attempt_id")).isEqualTo("attempt-1");
      assertThat(processingRow.get("vector_job_id")).isEqualTo("job-1");

      resetService.updateVectorStatusToPending(kbFailed);
      resetService.updateVectorStatusToPending(kbCompleted);

      for (Long id : new Long[]{kbFailed, kbCompleted}) {
        Map<String, Object> row = jdbc.queryForMap(
            "SELECT vector_status, vector_error, vector_attempt_id FROM knowledge_bases WHERE id = ?", id);
        assertThat(row.get("vector_status")).isEqualTo("PENDING");
        assertThat(row.get("vector_error")).isNull();
        assertThat(row.get("vector_attempt_id")).isNull();
      }
    } finally {
      releaseWorker1.countDown();
      executor.shutdownNow();
      cleanupKbAndVectors(kbProcessing);
      cleanupKbAndVectors(kbFailed);
      cleanupKbAndVectors(kbCompleted);
    }
  }

  @Test
  @DisplayName("晋升事务保存失败时回滚 vector_store 删旧/清孤儿/晋升并保持 PROCESSING，成功则提交")
  void activateVectorJobAndUpdateSnapshotRollsBackVectorStoreAndCommitsOnSuccess() {
    Long kbId = knowledgeBase(VectorStatus.PROCESSING, "attempt-current", "job-current");
    try {
      insertOfficialVector(kbId, "旧正式向量");
      insertTempVector(kbId, "job-orphan", "孤儿临时向量");
      insertTempVector(kbId, "job-current", "当前任务向量");

      VectorRepository realVectors = new VectorRepository(jdbc);
      var normalService = transactional(new KnowledgeBasePersistenceService(
          knowledgeBases, realVectors, mock(KbCategoryService.class),
          mock(OwnerScope.class), mock(KnowledgeBaseAccessService.class)));

      // 1. 失效代次被拒且不改向量表或状态
      assertThatThrownBy(() -> normalService.activateVectorJobAndUpdateSnapshot(
          kbId, "attempt-old", "job-current", 1, "{}"))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("执行权已失效");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_id' = ?",
          Long.class, kbId.toString())).isEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, "job-orphan")).isEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, "job-current")).isEqualTo(1L);

      // 2. 在 save(kb) 处失败时：已执行的删旧/清孤儿/晋升 SQL 与实体更新必须整体回滚
      AtomicInteger saveCalls = new AtomicInteger();
      KnowledgeBaseRepository failingSaveRepo = (KnowledgeBaseRepository) Proxy.newProxyInstance(
          KnowledgeBaseRepository.class.getClassLoader(),
          new Class<?>[]{KnowledgeBaseRepository.class},
          (proxy, method, args) -> {
            if ("save".equals(method.getName())) {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
              saveCalls.incrementAndGet();
              throw new IllegalStateException("模拟快照保存失败");
            }
            try {
              return method.invoke(knowledgeBases, args);
            } catch (InvocationTargetException e) {
              throw e.getTargetException();
            }
          });
      var failingService = transactional(new KnowledgeBasePersistenceService(
          failingSaveRepo, realVectors, mock(KbCategoryService.class),
          mock(OwnerScope.class), mock(KnowledgeBaseAccessService.class)));

      assertThatThrownBy(() -> failingService.activateVectorJobAndUpdateSnapshot(
          kbId, "attempt-current", "job-current", 1, "{\"chunkSize\":800}"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("模拟快照保存失败");

      assertThat(saveCalls.get()).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_id' = ?",
          Long.class, kbId.toString())).isEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, "job-orphan")).isEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, "job-current")).isEqualTo(1L);
      assertThat(jdbc.queryForObject(
          "SELECT metadata->>'kb_id' FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          String.class, "job-current")).isEqualTo("pending:" + kbId + ":job-current");
      Map<String, Object> afterRollback = jdbc.queryForMap(
          "SELECT vector_status, vector_attempt_id, vector_job_id, chunk_count FROM knowledge_bases WHERE id = ?",
          kbId);
      assertThat(afterRollback.get("vector_status")).isEqualTo("PROCESSING");
      assertThat(afterRollback.get("vector_attempt_id")).isEqualTo("attempt-current");
      assertThat(afterRollback.get("vector_job_id")).isEqualTo("job-current");
      assertThat(afterRollback.get("chunk_count")).isEqualTo(0);

      // 3. 正常提交：删旧、清孤儿、晋升当前向量并标 COMPLETED
      normalService.activateVectorJobAndUpdateSnapshot(
          kbId, "attempt-current", "job-current", 1, "{\"chunkSize\":800}");

      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_id' = ?",
          Long.class, kbId.toString())).isEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT content FROM vector_store WHERE metadata->>'kb_id' = ?",
          String.class, kbId.toString())).isEqualTo("当前任务向量");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_target_id' = ?",
          Long.class, kbId.toString())).isZero();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_id' LIKE ?",
          Long.class, "pending:" + kbId + ":%")).isZero();
      Map<String, Object> committed = jdbc.queryForMap(
          "SELECT vector_status, vector_attempt_id, chunk_count, vector_config FROM knowledge_bases WHERE id = ?",
          kbId);
      assertThat(committed.get("vector_status")).isEqualTo("COMPLETED");
      assertThat(committed.get("vector_attempt_id")).isNull();
      assertThat(committed.get("chunk_count")).isEqualTo(1);
      assertThat(committed.get("vector_config")).isEqualTo("{\"chunkSize\":800}");
    } finally {
      cleanupKbAndVectors(kbId);
    }
  }

  private void awaitRowLockWait(long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (System.nanoTime() < deadline) {
      Long waiters = jdbc.queryForObject(
          "SELECT COUNT(*) FROM pg_stat_activity WHERE datname = 'rag_it' "
              + "AND pid <> pg_backend_pid() AND state = 'active' "
              + "AND wait_event_type = 'Lock' AND wait_event IN ('transactionid', 'tuple')",
          Long.class);
      if (waiters != null && waiters > 0) {
        return;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("等待 PostgreSQL FOR UPDATE 行锁阻塞超时");
  }

  private Long knowledgeBase(VectorStatus status, String attemptId, String jobId) {
    KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
    kb.setFileHash(id());
    kb.setName("rag-it");
    kb.setOriginalFilename("rag-it.txt");
    kb.setVectorStatus(status);
    kb.setVectorAttemptId(attemptId);
    kb.setVectorJobId(jobId);
    kb.setVectorUpdatedAt(LocalDateTime.now());
    return knowledgeBases.saveAndFlush(kb).getId();
  }

  private void insertTempVector(Long kbId, String jobId, String content) {
    jdbc.update("INSERT INTO vector_store (id,content,metadata) VALUES (?::uuid,?::text,?::json)",
        id(), content, mapper.writeValueAsString(Map.of(
            "kb_id", "pending:" + kbId + ":" + jobId,
            "kb_target_id", kbId.toString(),
            "kb_vector_job_id", jobId)));
  }

  private void insertOfficialVector(Long kbId, String content) {
    jdbc.update("INSERT INTO vector_store (id,content,metadata) VALUES (?::uuid,?::text,?::json)",
        id(), content, mapper.writeValueAsString(Map.of("kb_id", kbId.toString())));
  }

  private void cleanupKbAndVectors(Long kbId) {
    if (kbId == null) {
      return;
    }
    jdbc.update("DELETE FROM vector_store WHERE metadata->>'kb_target_id' = ? "
        + "OR metadata->>'kb_id' = ? OR metadata->>'kb_id' LIKE ?",
        kbId.toString(), kbId.toString(), "pending:" + kbId + ":%");
    jdbc.update("DELETE FROM knowledge_bases WHERE id = ?", kbId);
  }

  private static String id() {
    return UUID.randomUUID().toString();
  }

  @SuppressWarnings("unchecked")
  private static <ServiceType> ServiceType transactional(ServiceType target) {
    TransactionInterceptor advice = new TransactionInterceptor(transactionManager,
        new AnnotationTransactionAttributeSource());
    advice.afterPropertiesSet();
    ProxyFactory factory = new ProxyFactory(target);
    factory.setProxyTargetClass(true);
    factory.addAdvice(advice);
    return (ServiceType) factory.getProxy();
  }

  @EnableAutoConfiguration
  @EntityScan(basePackages = "interview.guide.modules.knowledgebase.model")
  @EnableJpaRepositories(basePackages = "interview.guide.modules.knowledgebase.repository")
  static class KnowledgeBaseJpaConfig {
  }
}
