package interview.guide.modules.knowledgebase.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.repository.VectorRepository;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
import tools.jackson.databind.ObjectMapper;

/**
 * 向量登记事务的隔离 PostgreSQL 回归：用真实 Flyway 迁移出的 knowledge_bases / vector_store 表，
 * 全部经 Spring 事务代理调用，验证接管前清理与登记在同一事务内、清理失败整体回滚、
 * 并发代次护栏拦截滞后的旧 worker，且每个用例只清理自己创建的行。
 */
@EnabledIfEnvironmentVariable(named = "RAG_PG_INTEGRATION", matches = "true")
@DisplayName("向量登记事务回滚与并发代次护栏")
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
        + "OR metadata->>'kb_target_id' IN (SELECT id::text FROM knowledge_bases)");
  }

  @Test
  @DisplayName("登记事务内清理失败整体回滚：jobId/attemptId/status 回到原值，清理失败则临时向量不被清掉")
  void registrationRollsBackWhenCleanupFailsInsideTransaction() throws Exception {
    Long kbId = knowledgeBase(VectorStatus.PROCESSING, "attempt-current", "job-prev");
    // 本次任务的临时向量：由测试事务外先写入，登记事务回滚不会动它，用来证明清理失败即未清理。
    String thisJob = id();
    insertTempVector(kbId, thisJob, "本次任务向量");
    // 上一个任务遗留的孤儿临时向量：正常应在登记事务内被清掉，本次注入清理失败后应原样保留。
    insertTempVector(kbId, "job-prev", "上一任务孤儿");

    // 清理在事务内被调用并抛错：用委托真实 VectorRepository 的 mock 在 deleteOrphanTempVectors 注入失败
    VectorRepository realVectors = new VectorRepository(jdbc);
    VectorRepository failingVectors = mock(VectorRepository.class, delegatesTo(realVectors));
    doThrow(new BusinessException(ErrorCode.KNOWLEDGE_BASE_VECTORIZATION_FAILED, "清理失败注入"))
        .when(failingVectors).deleteOrphanTempVectors(kbId, thisJob);

    var service = transactional(new KnowledgeBasePersistenceService(
        knowledgeBases, failingVectors, mock(KbCategoryService.class), mock(OwnerScope.class),
        mock(KnowledgeBaseAccessService.class)));

    assertThatThrownBy(() -> service.registerVectorJob(kbId, "attempt-current", thisJob))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("清理失败注入");

    // 值级断言：登记被回滚，jobId 仍是上一个任务、attemptId/status 不变
    Map<String, Object> row = jdbc.queryForMap(
        "SELECT vector_job_id, vector_attempt_id, vector_status FROM knowledge_bases WHERE id = ?", kbId);
    assertThat(row.get("vector_job_id")).isEqualTo("job-prev");
    assertThat(row.get("vector_attempt_id")).isEqualTo("attempt-current");
    assertThat(row.get("vector_status")).isEqualTo("PROCESSING");
    // 清理在同一事务内被调用却抛错：临时向量清理未生效，本次与上一任务孤儿都仍在表里，
    // 证明"清理确实执行但失败"，而不是被跳过或静默吞掉；同时 knowledge_bases 行三字段已回滚。
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
        Long.class, thisJob)).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
        Long.class, "job-prev")).isEqualTo(1L);
    jdbc.update("DELETE FROM knowledge_bases WHERE id = ?", kbId);
  }

  @Test
  @DisplayName("登记成功：行锁内校验代次、登记 jobId 并清掉同库孤儿临时向量")
  void registrationCommitsJobIdAndCleansOrphanTempVectors() {
    Long kbId = knowledgeBase(VectorStatus.PROCESSING, "attempt-current", null);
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
    jdbc.update("DELETE FROM knowledge_bases WHERE id = ?", kbId);
  }

  @Test
  @DisplayName("并发代次护栏：滞后的旧 worker 在行锁内验权失败，绝不触碰向量表")
  void staleWorkerGenerationFenceRejectsLateRegistration() throws Exception {
    Long kbId = knowledgeBase(VectorStatus.PROCESSING, "attempt-old", "job-old");
    String oldAttempt = "attempt-old";
    String newAttempt = "attempt-new";
    String newJob = id();

    var service = transactional(new KnowledgeBasePersistenceService(
        knowledgeBases, new VectorRepository(jdbc), mock(KbCategoryService.class),
        mock(OwnerScope.class), mock(KnowledgeBaseAccessService.class)));

    // 旧 worker 先登记（行锁 + 代次校验通过）
    service.registerVectorJob(kbId, oldAttempt, "job-old");

    // 停顿期间执行权被收回：重置为 PENDING 并清空 attempt，新 worker 领取新代次
    knowledgeBases.findById(kbId).ifPresent(kb -> {
      kb.setVectorStatus(VectorStatus.PENDING);
      kb.setVectorAttemptId(null);
      knowledgeBases.saveAndFlush(kb);
    });
    assertThat(knowledgeBases.tryMarkVectorProcessing(kbId, newAttempt, LocalDateTime.now())).isEqualTo(1);
    service.registerVectorJob(kbId, newAttempt, newJob);
    insertTempVector(kbId, newJob, "新任务向量");

    // 滞后的旧 worker 恢复：行锁内代次已不符，直接拒绝，绝不触碰向量表
    assertThatThrownBy(() -> service.registerVectorJob(kbId, oldAttempt, "job-old-late"))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("执行权已失效");

    // 新 worker 的向量与 jobId 完好，旧 worker 没有误删
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
        Long.class, newJob)).isEqualTo(1L);
    Map<String, Object> row = jdbc.queryForMap(
        "SELECT vector_job_id, vector_attempt_id FROM knowledge_bases WHERE id = ?", kbId);
    assertThat(row.get("vector_job_id")).isEqualTo(newJob);
    assertThat(row.get("vector_attempt_id")).isEqualTo(newAttempt);
    jdbc.update("DELETE FROM knowledge_bases WHERE id = ?", kbId);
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

  private static String id() {
    return UUID.randomUUID().toString();
  }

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
