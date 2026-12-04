package interview.guide.modules.resume.service;

import interview.guide.common.ai.AiCostControl;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.FileHashService;
import interview.guide.infrastructure.export.PdfExportService;
import interview.guide.infrastructure.redis.InterviewSessionCache;
import interview.guide.infrastructure.redis.RedisService;
import interview.guide.modules.auth.security.AuthUserPrincipal;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.InterviewSessionDTO;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticeAnswerEntity;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.port.PaperQueryPort;
import interview.guide.modules.practice.port.EvaluateTaskPort;
import interview.guide.modules.practice.port.QuestionGenerationTaskPort;
import interview.guide.modules.practice.repository.InterviewAnswerRepository;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import interview.guide.modules.practice.service.InterviewPersistenceService;
import interview.guide.modules.practice.service.InterviewSessionService;
import interview.guide.modules.practice.service.PaperDraftService;
import interview.guide.modules.practice.service.EvaluationSubmissionService;
import interview.guide.modules.resume.mapper.ResumeMapper;
import interview.guide.modules.resume.model.AnalysisAvailability;
import interview.guide.modules.resume.model.PaperAnalysisEntity;
import interview.guide.modules.resume.model.ResumeDetailDTO;
import interview.guide.modules.resume.repository.ResumeAnalysisRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 历史已完成试卷开始作答 / 再练的隔离 PG 回归：
 * availability 是 legacy 唯一事实来源，startAttempt 复用 LEGACY_UNVERIFIED 会话、
 * 不新建第二条无任务会话、不回填身份、不自动重切、不动历史素材与恢复计数。
 */
@Tag("postgres")
@DisplayName("历史已完成试卷开始作答与再练的隔离回归")
class LegacyPaperAttemptPostgresIntegrationTest {
  private static final long OWNER_ID = 42L;

  private static ConfigurableApplicationContext context;
  private static JdbcTemplate jdbc;
  private static ResumeRepository papers;
  private static InterviewSessionRepository sessions;
  private static ResumeAnalysisRepository analyses;
  private static InterviewAnswerRepository answers;
  private static ObjectMapper mapper;

  private ResumePersistenceService resumePersistence;
  private InterviewPersistenceService interviewPersistence;
  private PaperExtractionAvailability availability;
  private PaperAttemptService attemptService;
  private ResumeHistoryService historyService;
  private static TransactionalExecutor transactions;

  @BeforeAll
  static void startIsolatedRepositories() {
    assertThat(System.getenv("GITHUB_ACTIONS")).isEqualTo("true");
    assertThat(System.getenv("RUNNER_ENVIRONMENT")).isEqualTo("github-hosted");
    assertThat(System.getenv("APP_IT_ISOLATED")).isEqualTo("true");
    assertThat(System.getenv("SPRING_DATASOURCE_URL"))
        .isEqualTo("jdbc:postgresql://localhost:5432/smart_quiz_it");
    context = new SpringApplicationBuilder(JpaConfig.class).web(WebApplicationType.NONE)
        .profiles("test", "it").properties(
            "spring.autoconfigure.exclude=org.redisson.spring.starter.RedissonAutoConfigurationV4,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration,"
                + "org.springframework.ai.vectorstore.pgvector.autoconfigure.PgVectorStoreAutoConfiguration")
        .run();
    jdbc = context.getBean(JdbcTemplate.class);
    assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("smart_quiz_it");
    papers = context.getBean(ResumeRepository.class);
    sessions = context.getBean(InterviewSessionRepository.class);
    analyses = context.getBean(ResumeAnalysisRepository.class);
    answers = context.getBean(InterviewAnswerRepository.class);
    mapper = new ObjectMapper();
    // 生产代码在 Web 请求里靠 open-in-view 维持会话；隔离测试没有 Web 层，
    // 统一用这个事务代理执行入口调用，保持与生产一致的"调用期间会话在线"语义。
    TransactionInterceptor advice = new TransactionInterceptor(
        context.getBean(PlatformTransactionManager.class), new AnnotationTransactionAttributeSource());
    advice.afterPropertiesSet();
    ProxyFactory factory = new ProxyFactory(new TransactionalExecutor());
    factory.setProxyTargetClass(true);
    factory.addAdvice(advice);
    transactions = (TransactionalExecutor) factory.getProxy();
  }

  @AfterAll
  static void closeRepositories() {
    if (context != null) {
      context.close();
    }
  }

  @BeforeEach
  void signInAsOwnerAndWireServices() {
    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
        new AuthUserPrincipal(OWNER_ID, "it", "隔离测试用户", Set.of("ROLE_USER"), Set.of()),
        "n/a", List.of()));

    OwnerScope ownerScope = new OwnerScope();
    ResumeMapper resumeMapper = Mappers.getMapper(ResumeMapper.class);
    interviewPersistence = new InterviewPersistenceService(
        ownerScope, sessions, answers, mock(PaperQueryPort.class), mapper);
    resumePersistence = new ResumePersistenceService(
        papers, analyses, mapper, resumeMapper, mock(FileHashService.class),
        ownerScope, interviewPersistence);
    availability = new PaperExtractionAvailability(mapper);

    // Redis 在隔离 PG CI 不可用：锁与缓存是并发护栏 / 缓存旁路，不影响数据库断言，
    // 这里用直通桩执行，让业务逻辑（核对、复用、拒绝）完整走真实代码路径。
    RedisService redisService = mock(RedisService.class);
    when(redisService.executeWithLock(anyString(), anyLong(), any(), any()))
        .thenAnswer(invocation -> ((RedisService.LockedOperation<?>) invocation.getArgument(3)).execute());
    PaperContentGuard contentGuard = new PaperContentGuard(redisService, sessions);
    InterviewSessionService interviewSessionService = new InterviewSessionService(
        interviewPersistence, new InterviewSessionCache(redisService, mapper), mapper,
        mock(EvaluateTaskPort.class),
        mock(QuestionGenerationTaskPort.class),
        redisService, mock(AiCostControl.class), new TransactionalExecutor(),
        mock(EvaluationSubmissionService.class),
        mock(PaperDraftService.class));
    attemptService = new PaperAttemptService(resumePersistence, interviewPersistence,
        interviewSessionService, mock(PaperStructureService.class), mock(ResumeUploadService.class),
        redisService, contentGuard, mock(AiCostControl.class), ownerScope, availability);
    historyService = new ResumeHistoryService(resumePersistence, interviewPersistence,
        mock(PdfExportService.class), mapper,
        resumeMapper, ownerScope, availability);
  }

  @Test
  @DisplayName("唯一未答 CREATED 会话复用原 sessionId：数量仍 1、恢复计数不变、不回填身份")
  void reusesSoleUnansweredCreatedSessionWithoutNewSession() {
    LegacyFixture fixture = legacyFixture(PracticeSessionEntity.SessionStatus.CREATED);

    ResumeDetailDTO detail = historyService.getResumeDetail(fixture.paperId());
    assertThat(detail.analysisAvailability()).isEqualTo(AnalysisAvailability.LEGACY_UNVERIFIED);
    assertThat(detail.canStartPractice()).isTrue();
    assertThat(detail.currentAnalysisSessionId()).isEqualTo(fixture.sessionId());

    InterviewSessionDTO started = transactions.call(() -> attemptService.startAttempt(fixture.paperId()));
    assertThat(started.sessionId()).isEqualTo(fixture.sessionId());

    // 会话数量仍 1：没有新建第二条无任务会话，legacy 试卷不会自毁为人工核对
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ?",
        Long.class, fixture.paperId())).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ? "
        + "AND source_type = 'PAPER' AND analysis_task_id IS NULL", Long.class, fixture.paperId())).isEqualTo(1L);
    // 恢复计数与切题任务身份保持原样：不回填、不自动重切
    assertThat(jdbc.queryForObject("SELECT analysis_recovery_count FROM practice_papers WHERE id = ?",
        Integer.class, fixture.paperId())).isZero();
    assertThat(jdbc.queryForObject("SELECT analysis_task_id FROM practice_papers WHERE id = ?",
        String.class, fixture.paperId())).isNull();
    assertThat(jdbc.queryForObject("SELECT analysis_task_id FROM practice_sessions WHERE session_id = ?",
        String.class, fixture.sessionId())).isNull();
    // 唯一未答 CREATED 会话被标记开始
    assertThat(jdbc.queryForObject("SELECT status FROM practice_sessions WHERE session_id = ?",
        String.class, fixture.sessionId())).isEqualTo("IN_PROGRESS");
  }

  @Test
  @DisplayName("已答 IN_PROGRESS 会话连续调用幂等：复用同一会话且会话数量仍 1")
  void answeredInProgressSessionIsIdempotentAcrossConsecutiveCalls() {
    LegacyFixture fixture = legacyFixture(PracticeSessionEntity.SessionStatus.IN_PROGRESS);
    jdbc.update("INSERT INTO practice_answers (session_id, question_index, answered_at) "
        + "SELECT id, 0, CURRENT_TIMESTAMP FROM practice_sessions WHERE session_id = ?", fixture.sessionId());

    InterviewSessionDTO first = transactions.call(() -> attemptService.startAttempt(fixture.paperId()));
    InterviewSessionDTO second = transactions.call(() -> attemptService.startAttempt(fixture.paperId()));
    assertThat(first.sessionId()).isEqualTo(fixture.sessionId());
    assertThat(second.sessionId()).isEqualTo(fixture.sessionId());

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ?",
        Long.class, fixture.paperId())).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT status FROM practice_sessions WHERE session_id = ?",
        String.class, fixture.sessionId())).isEqualTo("IN_PROGRESS");
    assertThat(jdbc.queryForObject("SELECT analysis_recovery_count FROM practice_papers WHERE id = ?",
        Integer.class, fixture.paperId())).isZero();
  }

  @Test
  @DisplayName("两会话 legacy 试卷拒绝开始作答：人工核对提示且不新建会话")
  void twoSessionLegacyPaperRejectsWithManualReviewAndNoNewSession() {
    LegacyFixture fixture = legacyFixture(PracticeSessionEntity.SessionStatus.CREATED);
    PracticeSessionEntity extra = new PracticeSessionEntity();
    extra.setSessionId(id());
    extra.setResume(papers.findById(fixture.paperId()).orElseThrow());
    extra.setOwnerId(OWNER_ID);
    extra.setSourceType("PAPER");
    extra.setPaperContentRevision(3L);
    extra.setTotalQuestions(1);
    extra.setPaperJson(PaperTree.fromFlatQuestions(
        List.of(InterviewQuestionDTO.create(0, "题目", "SHORT_ANSWER", "分类")), "试卷").toJson(mapper));
    sessions.saveAndFlush(extra);

    assertThatThrownBy(() -> transactions.call(() -> attemptService.startAttempt(fixture.paperId())))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining(PaperExtractionAvailability.LEGACY_MANUAL_REVIEW_MESSAGE);
    // 连续调用幂等拒绝：第二次也不会新建会话
    assertThatThrownBy(() -> transactions.call(() -> attemptService.startAttempt(fixture.paperId())))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining(PaperExtractionAvailability.LEGACY_MANUAL_REVIEW_MESSAGE);

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ?",
        Long.class, fixture.paperId())).isEqualTo(2L);
    assertThat(jdbc.queryForObject("SELECT analysis_recovery_count FROM practice_papers WHERE id = ?",
        Integer.class, fixture.paperId())).isZero();
  }

  @Test
  @DisplayName("零会话 legacy 试卷拒绝开始作答：不新建会话")
  void zeroSessionLegacyPaperRejectsWithoutNewSession() {
    LegacyFixture fixture = legacyFixture(PracticeSessionEntity.SessionStatus.CREATED);
    jdbc.update("DELETE FROM practice_sessions WHERE session_id = ?", fixture.sessionId());

    assertThatThrownBy(() -> transactions.call(() -> attemptService.startAttempt(fixture.paperId())))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining(PaperExtractionAvailability.LEGACY_MANUAL_REVIEW_MESSAGE);

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ?",
        Long.class, fixture.paperId())).isZero();
    assertThat(jdbc.queryForObject("SELECT analysis_recovery_count FROM practice_papers WHERE id = ?",
        Integer.class, fixture.paperId())).isZero();
  }

  @Test
  @DisplayName("代次不一致 legacy 试卷拒绝开始作答：提示版本已变更且不新建会话")
  void revisionMismatchLegacyPaperRejectsWithVersionChanged() {
    LegacyFixture fixture = legacyFixture(PracticeSessionEntity.SessionStatus.CREATED);
    // 试卷内容版本前进，会话冻结在旧版本：核对内部按会话版本比对不通过 → 人工核对
    jdbc.update("UPDATE practice_papers SET content_revision = 4 WHERE id = ?", fixture.paperId());

    assertThatThrownBy(() -> transactions.call(() -> attemptService.startAttempt(fixture.paperId())))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("该历史试卷版本已变更");

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ?",
        Long.class, fixture.paperId())).isEqualTo(1L);
  }

  @Test
  @DisplayName("再练入口对 legacy 试卷拒绝：历史试卷不支持再练，请先人工核对")
  void retryFromSessionRejectsLegacyPaper() {
    LegacyFixture fixture = legacyFixture(PracticeSessionEntity.SessionStatus.EVALUATED);

    assertThatThrownBy(() -> attemptService.startAttemptFromSession(fixture.sessionId()))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("历史试卷不支持再练，请先人工核对");

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ?",
        Long.class, fixture.paperId())).isEqualTo(1L);
  }

  @Test
  @DisplayName("唯一未答 IN_PROGRESS 会话复用原 sessionId：数量仍 1、恢复计数不变、不回填身份")
  void unansweredInProgressSessionReusesSameSession() {
    LegacyFixture fixture = legacyFixture(PracticeSessionEntity.SessionStatus.IN_PROGRESS);

    ResumeDetailDTO detail = historyService.getResumeDetail(fixture.paperId());
    assertThat(detail.analysisAvailability()).isEqualTo(AnalysisAvailability.LEGACY_UNVERIFIED);
    assertThat(detail.currentAnalysisSessionId()).isEqualTo(fixture.sessionId());
    assertThat(detail.canStartPractice()).isTrue();

    InterviewSessionDTO started = transactions.call(() -> attemptService.startAttempt(fixture.paperId()));
    assertThat(started.sessionId()).isEqualTo(fixture.sessionId());

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ?",
        Long.class, fixture.paperId())).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT status FROM practice_sessions WHERE session_id = ?",
        String.class, fixture.sessionId())).isEqualTo("IN_PROGRESS");
    assertThat(jdbc.queryForObject("SELECT analysis_task_id FROM practice_papers WHERE id = ?",
        String.class, fixture.paperId())).isNull();
    assertThat(jdbc.queryForObject("SELECT analysis_recovery_count FROM practice_papers WHERE id = ?",
        Integer.class, fixture.paperId())).isZero();
  }

  @Test
  @DisplayName("已交卷 COMPLETED legacy 试卷详情与开始作答契约一致：canStartPractice=false 且 startAttempt 拒绝")
  void completedLegacyPaperDisablesStartAndRejectsAttempt() {
    LegacyFixture fixture = legacyFixture(PracticeSessionEntity.SessionStatus.COMPLETED);

    ResumeDetailDTO detail = historyService.getResumeDetail(fixture.paperId());
    assertThat(detail.analysisAvailability()).isEqualTo(AnalysisAvailability.LEGACY_UNVERIFIED);
    assertThat(detail.currentAnalysisSessionId()).isEqualTo(fixture.sessionId());
    assertThat(detail.manualReviewReason()).isNull();
    assertThat(detail.canStartPractice()).isFalse();

    assertThatThrownBy(() -> transactions.call(() -> attemptService.startAttempt(fixture.paperId())))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("历史试卷不支持再练，请先人工核对");

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ?",
        Long.class, fixture.paperId())).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT status FROM practice_sessions WHERE session_id = ?",
        String.class, fixture.sessionId())).isEqualTo("COMPLETED");
    assertThat(jdbc.queryForObject("SELECT analysis_task_id FROM practice_papers WHERE id = ?",
        String.class, fixture.paperId())).isNull();
    assertThat(jdbc.queryForObject("SELECT analysis_recovery_count FROM practice_papers WHERE id = ?",
        Integer.class, fixture.paperId())).isZero();
  }

  @Test
  @DisplayName("已评卷 EVALUATED legacy 试卷详情与两个作答入口契约一致：均拒绝且无写库")
  void evaluatedLegacyPaperDisablesStartAndRejectsAttempt() {
    LegacyFixture fixture = legacyFixture(PracticeSessionEntity.SessionStatus.EVALUATED);

    ResumeDetailDTO detail = historyService.getResumeDetail(fixture.paperId());
    assertThat(detail.analysisAvailability()).isEqualTo(AnalysisAvailability.LEGACY_UNVERIFIED);
    assertThat(detail.currentAnalysisSessionId()).isEqualTo(fixture.sessionId());
    assertThat(detail.manualReviewReason()).isNull();
    assertThat(detail.canStartPractice()).isFalse();

    assertThatThrownBy(() -> transactions.call(() -> attemptService.startAttempt(fixture.paperId())))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("历史试卷不支持再练，请先人工核对");
    assertThatThrownBy(() -> attemptService.startAttemptFromSession(fixture.sessionId()))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("历史试卷不支持再练，请先人工核对");

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ?",
        Long.class, fixture.paperId())).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT status FROM practice_sessions WHERE session_id = ?",
        String.class, fixture.sessionId())).isEqualTo("EVALUATED");
    assertThat(jdbc.queryForObject("SELECT analysis_task_id FROM practice_papers WHERE id = ?",
        String.class, fixture.paperId())).isNull();
    assertThat(jdbc.queryForObject("SELECT analysis_recovery_count FROM practice_papers WHERE id = ?",
        Integer.class, fixture.paperId())).isZero();
  }

  @Test
  @DisplayName("人工核对 legacy 试卷存在同版本已答草稿时：currentAnalysisSessionId=null、canStartPractice=true 且可续答")
  void manualReviewLegacyPaperWithAnsweredDraftAllowsResumingWithoutCreatingSession() {
    LegacyFixture fixture = legacyFixture(PracticeSessionEntity.SessionStatus.IN_PROGRESS);
    jdbc.update("INSERT INTO practice_answers (session_id, question_index, answered_at) "
        + "SELECT id, 0, CURRENT_TIMESTAMP FROM practice_sessions WHERE session_id = ?", fixture.sessionId());
    PracticeSessionEntity extra = new PracticeSessionEntity();
    extra.setSessionId(id());
    extra.setResume(papers.findById(fixture.paperId()).orElseThrow());
    extra.setOwnerId(OWNER_ID);
    extra.setSourceType("PAPER");
    extra.setStatus(PracticeSessionEntity.SessionStatus.CREATED);
    extra.setPaperContentRevision(3L);
    extra.setTotalQuestions(1);
    extra.setPaperJson(PaperTree.fromFlatQuestions(
        List.of(InterviewQuestionDTO.create(0, "题目", "SHORT_ANSWER", "分类")), "试卷").toJson(mapper));
    sessions.saveAndFlush(extra);

    ResumeDetailDTO detail = historyService.getResumeDetail(fixture.paperId());
    assertThat(detail.analysisAvailability()).isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
    assertThat(detail.currentAnalysisSessionId()).isNull();
    assertThat(detail.manualReviewReason()).isEqualTo(PaperExtractionAvailability.LEGACY_MANUAL_REVIEW_MESSAGE);
    assertThat(detail.canStartPractice()).isTrue();

    InterviewSessionDTO resumed = transactions.call(() -> attemptService.startAttempt(fixture.paperId()));
    assertThat(resumed.sessionId()).isEqualTo(fixture.sessionId());

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ?",
        Long.class, fixture.paperId())).isEqualTo(2L);
    assertThat(jdbc.queryForObject("SELECT analysis_task_id FROM practice_papers WHERE id = ?",
        String.class, fixture.paperId())).isNull();
    assertThat(jdbc.queryForObject("SELECT analysis_recovery_count FROM practice_papers WHERE id = ?",
        Integer.class, fixture.paperId())).isZero();
  }

  private LegacyFixture legacyFixture(PracticeSessionEntity.SessionStatus status) {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setOwnerId(OWNER_ID);
    paper.setFileHash(id());
    paper.setOriginalFilename("legacy-paper.pdf");
    paper.setAnalysisStatus(AsyncTaskStatus.COMPLETED);
    paper.setAnalysisRecoveryCount(0);
    paper.setContentRevision(3L);
    paper = papers.saveAndFlush(paper);

    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setSessionId(id());
    session.setResume(paper);
    session.setOwnerId(OWNER_ID);
    session.setSourceType("PAPER");
    session.setStatus(status);
    session.setPaperContentRevision(3L);
    session.setTotalQuestions(1);
    session.setPaperJson(PaperTree.fromFlatQuestions(
        List.of(InterviewQuestionDTO.create(0, "题目", "SHORT_ANSWER", "分类")), "试卷").toJson(mapper));
    session = sessions.saveAndFlush(session);
    session = sessions.findBySessionId(session.getSessionId()).orElseThrow();

    PaperAnalysisEntity analysis = new PaperAnalysisEntity();
    analysis.setResume(paper);
    analysis.setPracticeSessionId(session.getSessionId());
    analysis.setQuestionCount(1);
    analysis.setSummary("完整摘要");
    analyses.saveAndFlush(analysis);

    return new LegacyFixture(paper.getId(), session.getSessionId());
  }

  private static String id() {
    return UUID.randomUUID().toString();
  }

  private record LegacyFixture(Long paperId, String sessionId) {
  }

  @EnableAutoConfiguration
  @EntityScan(basePackages = {"interview.guide.modules.practice.model",
      "interview.guide.modules.resume.model"})
  @EnableJpaRepositories(basePackages = {"interview.guide.modules.practice.repository",
      "interview.guide.modules.resume.repository"})
  static class JpaConfig {
  }
}
