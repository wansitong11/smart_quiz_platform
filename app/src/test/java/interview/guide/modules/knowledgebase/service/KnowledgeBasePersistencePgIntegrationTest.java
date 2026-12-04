package interview.guide.modules.knowledgebase.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.repository.VectorRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@EnabledIfEnvironmentVariable(named = "RAG_PG_INTEGRATION", matches = "true")
class KnowledgeBasePersistencePgIntegrationTest {
  @Test
  @DisplayName("生产事务代理提交新向量，失效代次及保存失败不破坏旧向量")
  void transactionProxyCommitsAndRollsBackVectorPromotion() throws Exception {
    try (var dataSource = new SingleConnectionDataSource(
        System.getenv("RAG_PG_URL"), System.getenv("RAG_PG_USER"), System.getenv("RAG_PG_PASSWORD"), true)) {
      var jdbc = new JdbcTemplate(dataSource);
      jdbc.execute("CREATE TEMP TABLE vector_store (id uuid PRIMARY KEY, content text, metadata json)");
      var knowledgeBaseRepository = mock(KnowledgeBaseRepository.class);
      var knowledgeBase = new KnowledgeBaseEntity();
      knowledgeBase.setVectorStatus(VectorStatus.PROCESSING);
      knowledgeBase.setVectorAttemptId("current");
      knowledgeBase.setVectorJobId("job");
      when(knowledgeBaseRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(knowledgeBase));
      var target = new KnowledgeBasePersistenceService(knowledgeBaseRepository, new VectorRepository(jdbc),
          mock(KbCategoryService.class), mock(OwnerScope.class), mock(KnowledgeBaseAccessService.class));
      var transaction = new TransactionInterceptor(new DataSourceTransactionManager(dataSource),
          new AnnotationTransactionAttributeSource());
      var proxyFactory = new ProxyFactory(target);
      proxyFactory.addAdvice(transaction);
      var service = (KnowledgeBasePersistenceService) proxyFactory.getProxy();

      jdbc.update("INSERT INTO vector_store VALUES (?::uuid, ?, ?::json)",
          "00000000-0000-0000-0000-000000000001", "旧正文", "{\"kb_id\":\"1\"}");
      jdbc.update("INSERT INTO vector_store VALUES (?::uuid, ?, ?::json)",
          "00000000-0000-0000-0000-000000000002", "新正文",
          "{\"kb_id\":\"pending:1:job\",\"kb_vector_job_id\":\"job\",\"kb_target_id\":\"1\"}");
      assertThatThrownBy(() -> service.activateVectorJobAndUpdateSnapshot(1L, "old", "job", 1, "{}"))
          .isInstanceOf(BusinessException.class);
      assertThat(jdbc.queryForList("SELECT content FROM vector_store ORDER BY content", String.class))
          .containsExactlyInAnyOrder("旧正文", "新正文");

      when(knowledgeBaseRepository.save(any())).thenAnswer(invocation -> {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
        throw new IllegalStateException("模拟快照保存失败");
      });
      assertThatThrownBy(() -> service.activateVectorJobAndUpdateSnapshot(1L, "current", "job", 1, "{}"))
          .isInstanceOf(IllegalStateException.class);
      assertThat(jdbc.queryForList("SELECT content FROM vector_store ORDER BY content", String.class))
          .containsExactlyInAnyOrder("旧正文", "新正文");
      assertThat(jdbc.queryForObject("SELECT metadata->>'kb_vector_job_id' FROM vector_store WHERE content='新正文'",
          String.class)).isEqualTo("job");

      doAnswer(invocation -> invocation.getArgument(0)).when(knowledgeBaseRepository).save(any());
      knowledgeBase.setVectorStatus(VectorStatus.PROCESSING);
      knowledgeBase.setVectorAttemptId("current");
      service.activateVectorJobAndUpdateSnapshot(1L, "current", "job", 1, "{}");
      assertThat(jdbc.queryForList("SELECT content FROM vector_store", String.class)).isEqualTo(List.of("新正文"));
      assertThat(jdbc.queryForObject("SELECT metadata->>'kb_id' FROM vector_store", String.class)).isEqualTo("1");
      assertThat(knowledgeBase.getChunkCount()).isEqualTo(1);
      assertThat(knowledgeBase.getVectorStatus()).isEqualTo(VectorStatus.COMPLETED);
    }
  }

  @Test
  @DisplayName("旧 worker 登记后停顿，恢复时执行权已失效，不误删新 worker 的临时向量")
  void staleWorkerAfterRegistrationCannotDeleteNewWorkerTempVectors() throws Exception {
    try (var dataSource = new SingleConnectionDataSource(
        System.getenv("RAG_PG_URL"), System.getenv("RAG_PG_USER"), System.getenv("RAG_PG_PASSWORD"), true)) {
      var jdbc = new JdbcTemplate(dataSource);
      jdbc.execute("CREATE TEMP TABLE vector_store (id uuid PRIMARY KEY, content text, metadata json)");
      // 被强杀的旧任务遗留的孤儿临时向量：新 worker 登记时按行锁清理掉
      jdbc.update("INSERT INTO vector_store VALUES (?::uuid, ?, ?::json)",
          "00000000-0000-0000-0000-000000000003", "孤儿",
          "{\"kb_id\":\"pending:1:old-job\",\"kb_target_id\":\"1\",\"kb_vector_job_id\":\"old-job\"}");
      var vectors = new VectorRepository(jdbc);
      // 旧 worker 视角：登记时仍持有 (attempt1)，save 之后停顿
      var staleRepository = mock(KnowledgeBaseRepository.class);
      var staleKb = new KnowledgeBaseEntity();
      staleKb.setVectorStatus(VectorStatus.PROCESSING);
      staleKb.setVectorAttemptId("attempt1");
      when(staleRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(staleKb));
      when(staleRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
      var staleService = new KnowledgeBasePersistenceService(staleRepository, vectors,
          mock(KbCategoryService.class), mock(OwnerScope.class), mock(KnowledgeBaseAccessService.class));

      // 旧 worker 在登记事务内完成清理并提交（此时孤儿已删，job1 已登记）
      staleService.registerVectorJob(1L, "attempt1", "job1");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store", Long.class)).isZero();

      // 停顿期间：用户重新向量化把状态改回 PENDING 并清空 attempt，新 worker 领取 (attempt2, job2)
      staleKb.setVectorStatus(VectorStatus.PROCESSING);
      staleKb.setVectorAttemptId("attempt2");
      when(staleRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(staleKb));
      var freshService = new KnowledgeBasePersistenceService(staleRepository, vectors,
          mock(KbCategoryService.class), mock(OwnerScope.class), mock(KnowledgeBaseAccessService.class));
      freshService.registerVectorJob(1L, "attempt2", "job2");
      jdbc.update("INSERT INTO vector_store VALUES (?::uuid, ?, ?::json)",
          "00000000-0000-0000-0000-000000000004", "新任务向量",
          "{\"kb_id\":\"pending:1:job2\",\"kb_target_id\":\"1\",\"kb_vector_job_id\":\"job2\"}");

      // 滞后的旧 worker 恢复：执行权已收回（attempt 变为 attempt2），登记即拒绝，绝不触碰向量表
      assertThatThrownBy(() -> staleService.registerVectorJob(1L, "attempt1", "job1-late"))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("执行权已失效");
      assertThat(jdbc.queryForList("SELECT content FROM vector_store", String.class))
          .isEqualTo(List.of("新任务向量"));
      assertThat(jdbc.queryForObject("SELECT metadata->>'kb_vector_job_id' FROM vector_store",
          String.class)).isEqualTo("job2");
    }
  }

  @Test
  @DisplayName("登记事务内清理失败则整体回滚，不留下无主 jobId")
  void registrationRollsBackWhenCleanupFails() throws Exception {
    try (var dataSource = new SingleConnectionDataSource(
        System.getenv("RAG_PG_URL"), System.getenv("RAG_PG_USER"), System.getenv("RAG_PG_PASSWORD"), true)) {
      var jdbc = new JdbcTemplate(dataSource);
      jdbc.execute("CREATE TEMP TABLE vector_store (id uuid PRIMARY KEY, content text, metadata json)");
      var vectors = mock(VectorRepository.class, delegatesTo(new VectorRepository(jdbc)));
      doThrow(new BusinessException(ErrorCode.KNOWLEDGE_BASE_VECTORIZATION_FAILED, "清理失败"))
          .when(vectors).deleteOrphanTempVectors(1L, "job2");
      var repository = mock(KnowledgeBaseRepository.class);
      var kb = new KnowledgeBaseEntity();
      kb.setVectorStatus(VectorStatus.PROCESSING);
      kb.setVectorAttemptId("attempt");
      when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(kb));
      when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
      var service = new KnowledgeBasePersistenceService(repository, vectors,
          mock(KbCategoryService.class), mock(OwnerScope.class), mock(KnowledgeBaseAccessService.class));

      assertThatThrownBy(() -> service.registerVectorJob(1L, "attempt", "job2"))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("清理失败");
    }
  }
}
