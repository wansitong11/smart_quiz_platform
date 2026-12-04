package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.infrastructure.file.FileHashService;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.infrastructure.file.ContentTypeDetectionService;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.common.config.StorageConfigProperties;
import interview.guide.modules.resume.mapper.ResumeMapper;
import interview.guide.infrastructure.redis.InterviewSessionCache;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.interview.service.InterviewEvaluationFinishService;
import interview.guide.modules.interview.service.InterviewQuestionService;
import interview.guide.modules.interview.service.SessionQuestionGenerationService;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseQuestionEntity;
import interview.guide.modules.knowledgebase.model.QuestionGenStatus;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseQuestionRepository;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.repository.VectorRepository;
import interview.guide.modules.knowledgebase.service.KnowledgeBasePersistenceService;
import interview.guide.modules.knowledgebase.service.QuestionGenerationStateService;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.InterviewReportDTO;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PaperNode;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.model.QuestionGenRequestSnapshot;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import interview.guide.modules.practice.service.InterviewPersistenceService;
import interview.guide.modules.practice.service.SessionAssetReadService;
import interview.guide.modules.quiz.repository.WrongQuestionAttemptEventRepository;
import interview.guide.modules.quiz.service.WrongQuestionBookService;
import interview.guide.modules.resume.model.PageSource;
import interview.guide.modules.resume.model.PageStatus;
import interview.guide.modules.resume.model.PaperAssetEntity;
import interview.guide.modules.resume.model.AnalysisAvailability;
import interview.guide.modules.resume.model.PaperAnalysisEntity;
import interview.guide.modules.resume.model.PaperPageEntity;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import interview.guide.modules.resume.repository.PaperPageRepository;
import interview.guide.modules.resume.repository.ResumeAnalysisRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import interview.guide.modules.voiceinterview.model.OralPracticeEvaluationEntity;
import interview.guide.modules.voiceinterview.model.OralPracticeSessionEntity;
import interview.guide.modules.voiceinterview.model.VoiceEvaluationVersionEntity;
import interview.guide.modules.voiceinterview.repository.VoiceEvaluationVersionRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewSessionRepository;
import interview.guide.modules.voiceinterview.service.VoiceEvaluationFinishService;
import java.time.LocalDateTime;
import java.net.URI;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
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
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Tag("postgres")
@DisplayName("八链路发布边界故障与恢复")
class AsyncRecoveryFaultPostgresIntegrationTest {
  private static ConfigurableApplicationContext context;
  private static JdbcTemplate jdbc;
  private static ResumeRepository papers;
  private static PaperPageRepository pages;
  private static PaperAssetRepository assets;
  private static InterviewSessionRepository sessions;
  private static KnowledgeBaseRepository knowledgeBases;
  private static ObjectMapper mapper;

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
                + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration")
        .run();
    jdbc = context.getBean(JdbcTemplate.class);
    assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("smart_quiz_it");
    papers = context.getBean(ResumeRepository.class);
    pages = context.getBean(PaperPageRepository.class);
    assets = context.getBean(PaperAssetRepository.class);
    sessions = context.getBean(InterviewSessionRepository.class);
    knowledgeBases = context.getBean(KnowledgeBaseRepository.class);
    mapper = new ObjectMapper();
  }

  @AfterAll
  static void closeRepositories() {
    if (context != null) {
      context.close();
    }
  }

  @Test
  @DisplayName("A 输入路由写入失败回滚页面，重试只发布一份")
  void inputRouteFailureRollsBackPages() {
    PracticePaperEntity paper = paper();
    paper.setInputStatus(AsyncTaskStatus.PROCESSING);
    paper.setInputTaskId(id());
    paper.setInputAttemptId(id());
    papers.saveAndFlush(paper);
    PaperPageEntity page = page(paper.getId(), 1, PageStatus.READY);
    page.setTextContent("可发布正文");
    var prepared = new PaperRecognitionService.PreparedInputPages(List.of(page), List.of());
    JdbcTemplate failing = mock(JdbcTemplate.class, delegatesTo(jdbc));
    doThrow(fault()).when(failing).update(eq("INSERT INTO paper_input_routes "
        + "(input_task_id, paper_id, downstream_type, created_at) VALUES (?, ?, ?, ?)"), any(Object[].class));
    var broken = transactional(new PaperInputPublishService(papers, pages, assets, new PageTextMerger(), failing));

    assertThatThrownBy(() -> broken.publish(paper.getId(), paper.getInputTaskId(),
        paper.getInputAttemptId(), "PDF", false, prepared)).isInstanceOf(BusinessException.class);
    assertThat(pages.countByPaperId(paper.getId())).isZero();
    assertThat(papers.findById(paper.getId()).orElseThrow().getInputStatus()).isEqualTo(AsyncTaskStatus.PROCESSING);

    var healthy = transactional(new PaperInputPublishService(papers, pages, assets, new PageTextMerger(), jdbc));
    var retry = new PaperRecognitionService.PreparedInputPages(
        List.of(textPage(paper.getId())), List.of());
    healthy.publish(paper.getId(), paper.getInputTaskId(), paper.getInputAttemptId(), "PDF", false, retry);
    assertThatThrownBy(() -> healthy.publish(paper.getId(), paper.getInputTaskId(),
        paper.getInputAttemptId(), "PDF", false, retry)).isInstanceOf(BusinessException.class);
    assertThat(pages.countByPaperId(paper.getId())).isEqualTo(1);
  }

  @Test
  @DisplayName("B 识别素材发布失败回滚页状态、素材和候选，重试可发布")
  void recognitionPublishFailureKeepsUploadedCandidate() {
    PracticePaperEntity paper = paper();
    String task = id();
    String attempt = id();
    String pageAttempt = id();
    paper.setRecognitionTaskId(task);
    paper.setRecognitionAttemptId(attempt);
    paper.setRecognitionTaskOwnerId(42L);
    paper.setRecognitionStatus(RecognitionStatus.PROCESSING);
    papers.saveAndFlush(paper);
    PaperPageEntity page = page(paper.getId(), 1, PageStatus.PROCESSING);
    page.setRecognitionAttemptId(pageAttempt);
    pages.saveAndFlush(page);
    String objectKey = "fault-test/" + id();
    jdbc.update("INSERT INTO paper_recognition_object_candidates "
            + "(object_key,paper_id,recognition_task_id,recognition_attempt_id,owner_id,page_no,"
            + "page_attempt_id,sha256,content_length,verified,state,created_at) "
            + "VALUES (?,?,?,?,42,1,?,?,1,TRUE,'UPLOADED',CURRENT_TIMESTAMP)",
        objectKey, paper.getId(), task, attempt, pageAttempt, "a".repeat(64));
    JdbcTemplate failing = mock(JdbcTemplate.class, delegatesTo(jdbc));
    doThrow(fault()).when(failing).update(eq("UPDATE paper_recognition_object_candidates SET state = 'PUBLISHED' "
        + "WHERE object_key = ? AND paper_id = ? AND recognition_task_id = ? "
        + "AND recognition_attempt_id = ? AND owner_id = ? AND page_no = ? "
        + "AND page_attempt_id = ? AND state = 'PUBLISHING' AND verified = TRUE"), any(Object[].class));
    var broken = transactional(new PaperRecognitionPagePublishService(papers, pages, assets,
        failing, mock(PaperContentGuard.class), mapper));
    assertThatThrownBy(() -> broken.publish(paper.getId(), 1, task, attempt, 42L, pageAttempt,
        "正文", true, null, "test", null, List.of(figure(paper.getId(), objectKey, pageAttempt))))
        .isInstanceOf(BusinessException.class);
    assertThat(pages.findByPaperIdAndPageNo(paper.getId(), 1).orElseThrow().getStatus()).isEqualTo(PageStatus.PROCESSING);
    assertThat(assets.findByPaperIdOrderByIdAsc(paper.getId())).isEmpty();
    assertThat(jdbc.queryForObject("SELECT state FROM paper_recognition_object_candidates WHERE object_key = ?",
        String.class, objectKey)).isEqualTo("UPLOADED");
    var healthy = transactional(new PaperRecognitionPagePublishService(papers, pages, assets,
        jdbc, mock(PaperContentGuard.class), mapper));
    assertThat(healthy.publish(paper.getId(), 1, task, attempt, 42L, pageAttempt, "正文", true,
        null, "test", null, List.of(figure(paper.getId(), objectKey, pageAttempt)))).isTrue();
    assertThat(healthy.publish(paper.getId(), 1, task, attempt, 42L, pageAttempt, "正文", true,
        null, "test", null, List.of())).isFalse();
    assertThat(assets.findByPaperIdOrderByIdAsc(paper.getId())).hasSize(1);
  }

  @Test
  @DisplayName("C 切题摘要失败回滚已创建会话，不留下孤儿会话")
  void extractionSummaryFailureRollsBackSession() {
    PracticePaperEntity paper = paper();
    paper.setAnalysisStatus(AsyncTaskStatus.PROCESSING);
    paper.setAnalysisTaskId(id());
    paper.setAnalysisAttemptId(id());
    papers.saveAndFlush(paper);
    InterviewPersistenceService persistence = mock(InterviewPersistenceService.class);
    when(persistence.saveExtractionSession(anyString(), eq(paper.getId()), anyInt(), any(), anyString(),
        anyString(), any(), eq(paper.getAnalysisTaskId()))).thenAnswer(invocation -> {
          PracticeSessionEntity session = new PracticeSessionEntity();
          session.setSessionId(invocation.getArgument(0));
          session.setResume(paper);
          session.setAnalysisTaskId(paper.getAnalysisTaskId());
          return sessions.saveAndFlush(session);
        });
    ResumeAnalysisRepository summaries = mock(ResumeAnalysisRepository.class);
    when(summaries.save(any())).thenThrow(fault());
    var service = transactional(new ResumePersistenceService(papers, summaries, mapper,
        mock(ResumeMapper.class), mock(FileHashService.class), mock(OwnerScope.class), persistence));
    PaperTree tree = PaperTree.fromFlatQuestions(List.of(question()), "math");
    PaperExtractionResult result = new PaperExtractionResult("math", tree, tree.flattenQuestions(),
        5, Map.of(), List.of());

    assertThatThrownBy(() -> service.finishExtraction(paper.getId(), paper.getAnalysisAttemptId(),
        paper.getAnalysisTaskId(), result)).isInstanceOf(BusinessException.class);

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE analysis_task_id = ?",
        Long.class, paper.getAnalysisTaskId())).isZero();
    assertThat(papers.findById(paper.getId()).orElseThrow().getAnalysisStatus()).isEqualTo(AsyncTaskStatus.PROCESSING);
  }

  @Test
  @DisplayName("D 面试出题提交后缓存失败仍保留完成结果，旧执行不能覆盖")
  void questionCacheFailureKeepsCommittedQuestions() {
    PracticeSessionEntity session = session();
    session.setQuestionStatus(AsyncTaskStatus.PROCESSING);
    session.setQuestionAttemptId(id());
    session.setQuestionGenRequestJson(mapper.writeValueAsString(new QuestionGenRequestSnapshot(
        "", null, "math", "mid", 1, List.of(), null, "default")));
    sessions.saveAndFlush(session);
    InterviewQuestionService generator = mock(InterviewQuestionService.class);
    when(generator.generateQuestionsBySkill(any(), any(), any(), any(), anyInt(), anyList(), anyList(), any()))
        .thenReturn(List.of(question()));
    InterviewSessionCache cache = mock(InterviewSessionCache.class);
    doThrow(fault()).when(cache).saveSession(any(), any(), any(), any(), any(), any(), anyInt(), any());
    var service = new SessionQuestionGenerationService(generator, mock(InterviewPersistenceService.class),
        sessions, cache, mapper);

    service.generate(session.getSessionId(), session.getQuestionAttemptId());

    PracticeSessionEntity saved = sessions.findBySessionId(session.getSessionId()).orElseThrow();
    assertThat(saved.getQuestionStatus()).isEqualTo(AsyncTaskStatus.COMPLETED);
    assertThat(PaperTree.parse(mapper, saved.getPaperJson()).flattenQuestions()).hasSize(1);
    assertThat(sessions.completeQuestionGenIfProcessing(session.getSessionId(), "old-attempt", "{}", 9,
        LocalDateTime.now())).isZero();
  }

  @Test
  @DisplayName("E 评分写报告后错题失败，报告与完成状态一起回滚")
  void evaluationFailureRollsBackReport() {
    PracticeSessionEntity session = session();
    session.setEvaluateStatus(AsyncTaskStatus.PROCESSING);
    session.setEvaluateAttemptId(id());
    session.setTotalQuestions(1);
    sessions.saveAndFlush(session);
    InterviewPersistenceService persistence = mock(InterviewPersistenceService.class);
    doAnswer(invocation -> {
      jdbc.update("UPDATE practice_sessions SET overall_score = 88 WHERE session_id = ?", session.getSessionId());
      return null;
    }).when(persistence).saveReport(eq(session.getSessionId()), any());
    WrongQuestionBookService wrong = mock(WrongQuestionBookService.class);
    doThrow(fault()).when(wrong).recordAttemptResults(session.getSessionId());
    var service = transactional(new InterviewEvaluationFinishService(sessions, persistence, wrong,
        mock(WrongQuestionAttemptEventRepository.class)));
    InterviewReportDTO report = mock(InterviewReportDTO.class);
    InterviewReportDTO.QuestionEvaluation detail = mock(InterviewReportDTO.QuestionEvaluation.class);
    when(detail.question()).thenReturn("题目");
    when(report.totalQuestions()).thenReturn(1);
    when(report.questionDetails()).thenReturn(List.of(detail));

    assertThatThrownBy(() -> service.finish(session.getSessionId(), session.getEvaluateAttemptId(), report))
        .isInstanceOf(BusinessException.class);

    PracticeSessionEntity saved = sessions.findBySessionId(session.getSessionId()).orElseThrow();
    assertThat(saved.getOverallScore()).isNull();
    assertThat(saved.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.PROCESSING);
  }

  @Test
  @DisplayName("F 语音版本写入后状态保存失败，版本和完成指针一起回滚")
  void voiceFailureRollsBackNewVersion() {
    var voiceSessions = context.getBean(VoiceInterviewSessionRepository.class);
    var versions = context.getBean(VoiceEvaluationVersionRepository.class);
    OralPracticeSessionEntity session = OralPracticeSessionEntity.builder().roleType("test")
        .evaluateStatus(AsyncTaskStatus.PROCESSING).evaluateAttemptId(id())
        .evaluateCompletedAttemptId("previous").build();
    voiceSessions.saveAndFlush(session);
    VoiceEvaluationVersionEntity previous = new VoiceEvaluationVersionEntity();
    previous.setSessionId(session.getId());
    previous.setAttemptId("previous");
    previous.setResultJson("{\"feedback\":\"历史结果\"}");
    versions.saveAndFlush(previous);
    VoiceInterviewSessionRepository failing = mock(VoiceInterviewSessionRepository.class, delegatesTo(voiceSessions));
    doThrow(fault()).when(failing).save(any());
    var service = transactional(new VoiceEvaluationFinishService(failing, versions, mapper));
    var result = OralPracticeEvaluationEntity.builder().overallFeedback("反馈")
        .questionEvaluationsJson("[{}]").build();

    assertThatThrownBy(() -> service.finish(session.getId(), session.getEvaluateAttemptId(), result))
        .isInstanceOf(BusinessException.class);

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM voice_evaluation_versions WHERE session_id = ?",
        Long.class, session.getId())).isEqualTo(1);
    assertThat(versions.findById(previous.getId()).orElseThrow().getResultJson())
        .isEqualTo(previous.getResultJson());
    assertThat(voiceSessions.findById(session.getId()).orElseThrow().getEvaluateCompletedAttemptId())
        .isEqualTo("previous");
  }

  @Test
  @DisplayName("G 资料出题追加后统计失败，追加题目回滚且不动历史题")
  void knowledgeQuestionsFailureRollsBackAppend() {
    KnowledgeBaseEntity kb = knowledgeBase();
    kb.setQuestionGenStatus(QuestionGenStatus.PROCESSING);
    kb.setQuestionGenTaskId(id());
    knowledgeBases.saveAndFlush(kb);
    var questions = context.getBean(KnowledgeBaseQuestionRepository.class);
    KnowledgeBaseQuestionEntity historical = new KnowledgeBaseQuestionEntity();
    historical.setKnowledgeBase(kb);
    historical.setQuestion("历史题目");
    questions.saveAndFlush(historical);
    KnowledgeBaseQuestionRepository failing = mock(KnowledgeBaseQuestionRepository.class, delegatesTo(questions));
    doThrow(fault()).when(failing).countByKnowledgeBase_Id(kb.getId());
    var service = transactional(new QuestionGenerationStateService(mock(OwnerScope.class), knowledgeBases, failing, mapper));
    KnowledgeBaseQuestionEntity question = new KnowledgeBaseQuestionEntity();
    question.setQuestion("新增题目");

    assertThatThrownBy(() -> service.appendQuestionsAndComplete(kb.getId(), kb.getQuestionGenTaskId(),
        List.of(question), 0)).isInstanceOf(BusinessException.class);

    assertThat(questions.countByKnowledgeBase_Id(kb.getId())).isEqualTo(1);
    assertThat(questions.findById(historical.getId()).orElseThrow().getQuestion()).isEqualTo("历史题目");
    assertThat(knowledgeBases.findById(kb.getId()).orElseThrow().getQuestionGenStatus())
        .isEqualTo(QuestionGenStatus.PROCESSING);
  }

  @Test
  @DisplayName("H 向量提升数量不完整时旧向量、临时向量和状态全部回滚")
  void vectorPromotionFailurePreservesOldVectors() {
    KnowledgeBaseEntity kb = knowledgeBase();
    kb.setVectorStatus(VectorStatus.PROCESSING);
    kb.setVectorAttemptId(id());
    kb.setVectorJobId(id());
    knowledgeBases.saveAndFlush(kb);
    String oldVector = id();
    String newVector = id();
    jdbc.update("INSERT INTO vector_store (id,content,metadata) VALUES (?::uuid,'old',?::json)",
        oldVector, mapper.writeValueAsString(Map.of("kb_id", kb.getId().toString())));
    jdbc.update("INSERT INTO vector_store (id,content,metadata) VALUES (?::uuid,'new',?::json)",
        newVector, mapper.writeValueAsString(Map.of("kb_id", "pending:" + kb.getId(),
            "kb_target_id", kb.getId().toString(), "kb_vector_job_id", kb.getVectorJobId())));
    var service = transactional(new KnowledgeBasePersistenceService(knowledgeBases, new VectorRepository(jdbc),
        null, mock(OwnerScope.class), null));

    assertThatThrownBy(() -> service.activateVectorJobAndUpdateSnapshot(kb.getId(), kb.getVectorAttemptId(),
        kb.getVectorJobId(), 2, "{}")).isInstanceOf(BusinessException.class);

    assertThat(jdbc.queryForObject("SELECT content FROM vector_store WHERE id = ?::uuid", String.class, oldVector))
        .isEqualTo("old");
    assertThat(jdbc.queryForObject("SELECT metadata->>'kb_vector_job_id' FROM vector_store WHERE id = ?::uuid",
        String.class, newVector)).isEqualTo(kb.getVectorJobId());
    assertThat(knowledgeBases.findById(kb.getId()).orElseThrow().getVectorStatus()).isEqualTo(VectorStatus.PROCESSING);
  }

  @Test
  @DisplayName("H2 强杀残留的临时向量在晋升时被清理，且不动其他知识库向量")
  void orphanTempVectorsCleanedOnPromotion() {
    KnowledgeBaseEntity kb = knowledgeBase();
    kb.setVectorStatus(VectorStatus.PROCESSING);
    kb.setVectorAttemptId(id());
    kb.setVectorJobId(id());
    knowledgeBases.saveAndFlush(kb);
    String currentJobId = kb.getVectorJobId();
    String orphanJobId = id();
    String currentVector = id();
    String orphanVector = id();
    String oldOfficialVector = id();
    String otherVector = id();
    // 其他知识库已发布的正式向量：本次晋升不得波及
    jdbc.update("INSERT INTO vector_store (id,content,metadata) VALUES (?::uuid,'other',?::json)",
        otherVector, mapper.writeValueAsString(Map.of("kb_id", "999999")));
    // 旧版本正式向量：晋升时按替换语义删除
    jdbc.update("INSERT INTO vector_store (id,content,metadata) VALUES (?::uuid,'old',?::json)",
        oldOfficialVector, mapper.writeValueAsString(Map.of("kb_id", kb.getId().toString())));
    // 当前任务的临时向量：必须保留并被提升为正式向量
    jdbc.update("INSERT INTO vector_store (id,content,metadata) VALUES (?::uuid,'current',?::json)",
        currentVector, mapper.writeValueAsString(Map.of("kb_id", "pending:" + kb.getId() + ":" + currentJobId,
            "kb_target_id", kb.getId().toString(), "kb_vector_job_id", currentJobId)));
    // 被强杀任务留下的孤儿临时向量：晋升时必须清掉
    jdbc.update("INSERT INTO vector_store (id,content,metadata) VALUES (?::uuid,'orphan',?::json)",
        orphanVector, mapper.writeValueAsString(Map.of("kb_id", "pending:" + kb.getId() + ":" + orphanJobId,
            "kb_target_id", kb.getId().toString(), "kb_vector_job_id", orphanJobId)));
    var service = transactional(new KnowledgeBasePersistenceService(knowledgeBases, new VectorRepository(jdbc),
        null, mock(OwnerScope.class), null));

    service.activateVectorJobAndUpdateSnapshot(kb.getId(), kb.getVectorAttemptId(), currentJobId, 1, "{}");

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE id = ?::uuid",
        Long.class, orphanVector)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_target_id' = ?",
        Long.class, kb.getId().toString())).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_id' LIKE ?",
        Long.class, "pending:" + kb.getId() + ":%")).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_id' = ?",
        Long.class, kb.getId().toString())).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT metadata->>'kb_id' FROM vector_store WHERE id = ?::uuid",
        String.class, currentVector)).isEqualTo(kb.getId().toString());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE id = ?::uuid",
        Long.class, otherVector)).isEqualTo(1L);
    assertThat(knowledgeBases.findById(kb.getId()).orElseThrow().getVectorStatus()).isEqualTo(VectorStatus.COMPLETED);
  }

  @Test
  @DisplayName("H3 旧 worker 登记后停顿，新 worker 领取并写临时向量，旧 worker 恢复不误删")
  void staleWorkerResumeDoesNotDeleteNewWorkerTempVectors() {
    KnowledgeBaseEntity kb = knowledgeBase();
    String oldAttempt = id();
    String oldJob = id();
    String newAttempt = id();
    String newJob = id();
    kb.setVectorStatus(VectorStatus.PROCESSING);
    kb.setVectorAttemptId(oldAttempt);
    knowledgeBases.saveAndFlush(kb);
    String orphanVector = id();
    String newWorkerVector = id();
    // 被强杀的旧任务遗留的孤儿临时向量：新 worker 登记时在同一行锁事务内清掉
    jdbc.update("INSERT INTO vector_store (id,content,metadata) VALUES (?::uuid,'orphan',?::json)",
        orphanVector, mapper.writeValueAsString(Map.of("kb_id", "pending:" + kb.getId() + ":old-job",
            "kb_target_id", kb.getId().toString(), "kb_vector_job_id", "old-job")));
    var service = transactional(new KnowledgeBasePersistenceService(knowledgeBases,
        new VectorRepository(jdbc), null, mock(OwnerScope.class), null));

    // 旧 worker 完成登记（行锁 + 代次校验 + 接管前清理都在这一事务内），然后停顿
    service.registerVectorJob(kb.getId(), oldAttempt, oldJob);
    // vector_store 全表共享，其他用例遗留的正式向量行不参与清理：只断言本知识库的临时向量被清掉
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_target_id' = ?",
        Long.class, kb.getId().toString())).isZero();

    // 停顿期间执行权被收回：重新向量化把状态改回 PENDING 并清空 attempt，新 worker 领取新代次
    kb.setVectorStatus(VectorStatus.PENDING);
    kb.setVectorAttemptId(null);
    knowledgeBases.saveAndFlush(kb);
    assertThat(knowledgeBases.tryMarkVectorProcessing(kb.getId(), newAttempt, LocalDateTime.now())).isEqualTo(1);
    service.registerVectorJob(kb.getId(), newAttempt, newJob);
    jdbc.update("INSERT INTO vector_store (id,content,metadata) VALUES (?::uuid,'new',?::json)",
        newWorkerVector, mapper.writeValueAsString(Map.of("kb_id", "pending:" + kb.getId() + ":" + newJob,
            "kb_target_id", kb.getId().toString(), "kb_vector_job_id", newJob)));

    // 滞后的旧 worker 恢复：行锁内验权失败，直接拒绝，绝不触碰向量表
    assertThatThrownBy(() -> service.registerVectorJob(kb.getId(), oldAttempt, oldJob))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("执行权已失效");
    assertThat(jdbc.queryForObject("SELECT content FROM vector_store WHERE metadata->>'kb_target_id' = ?",
        String.class, kb.getId().toString())).isEqualTo("new");
    assertThat(jdbc.queryForObject("SELECT metadata->>'kb_vector_job_id' FROM vector_store WHERE metadata->>'kb_target_id' = ?",
        String.class, kb.getId().toString())).isEqualTo(newJob);
  }

  @Test
  @DisplayName("legacy 已完成试卷核对通过：不重跑、不新建会话、恢复计数与会话素材不变")
  void legacyCompletedPaperReusesVerifiedArtifactsWithoutRerun() {
    LegacyPaper legacy = legacyPaper();
    var availability = new PaperExtractionAvailability(mapper);

    PaperExtractionAvailability.ReviewOutcome outcome = availability.review(
        legacy.paper(), List.of(legacy.session()), List.of(legacy.analysis()));

    assertThat(outcome.availability())
        .isEqualTo(AnalysisAvailability.LEGACY_UNVERIFIED);
    assertThat(outcome.manualReviewReason()).isNull();
    assertThat(outcome.session()).isSameAs(legacy.session());
    // 核对是只读的：不回填任何任务身份、不新建会话、不动恢复计数、不动会话页素材
    PracticePaperEntity after = papers.findById(legacy.paper().getId()).orElseThrow();
    assertThat(after.getAnalysisTaskId()).isNull();
    assertThat(after.getAnalysisRecoveryCount()).isZero();
    assertThat(after.getContentRevision()).isEqualTo(legacy.paper().getContentRevision());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE resume_id = ?",
        Long.class, legacy.paper().getId())).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT analysis_task_id FROM practice_sessions WHERE session_id = ?",
        String.class, legacy.session().getSessionId())).isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM paper_analyses WHERE resume_id = ?",
        Long.class, legacy.paper().getId())).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM paper_assets WHERE paper_id = ?",
        Long.class, legacy.paper().getId())).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT storage_key FROM paper_assets WHERE paper_id = ?",
        String.class, legacy.paper().getId())).isEqualTo(legacy.asset().getStorageKey());
  }

  @Test
  @DisplayName("legacy 五种不符情况都要人工核对且不写库")
  void legacyCompletedPaperFiveMismatchesRequireManualReview() {
    var analyses = context.getBean(ResumeAnalysisRepository.class);
    var availability = new PaperExtractionAvailability(mapper);
    String expected = PaperExtractionAvailability.LEGACY_MANUAL_REVIEW_MESSAGE;

    // 反例 1：零个会话
    LegacyPaper zero = legacyPaper();
    assertThat(availability.review(zero.paper(), List.of(), List.of(zero.analysis())).availability())
        .isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
    assertThat(availability.review(zero.paper(), List.of(), List.of(zero.analysis())).manualReviewReason())
        .isEqualTo(expected);

    // 反例 2：两个无任务会话
    LegacyPaper two = legacyPaper();
    PracticeSessionEntity extra = new PracticeSessionEntity();
    extra.setSessionId(id());
    extra.setResume(two.paper());
    extra.setResumeId(two.paper().getId());
    extra.setOwnerId(42L);
    extra.setSourceType("PAPER");
    extra.setPaperContentRevision(two.paper().getContentRevision());
    extra.setTotalQuestions(1);
    extra.setPaperJson(two.session().getPaperJson());
    sessions.saveAndFlush(extra);
    assertThat(availability.review(two.paper(), List.of(two.session(), extra), List.of(two.analysis()))
        .availability())
        .isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);

    // 反例 3：摘要为空
    LegacyPaper noSummary = legacyPaper();
    noSummary.analysis().setSummary(null);
    assertThat(availability.review(noSummary.paper(), List.of(noSummary.session()),
        List.of(noSummary.analysis())).availability())
        .isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);

    // 反例 4：摘要题数与会话不符
    LegacyPaper countMismatch = legacyPaper();
    countMismatch.analysis().setQuestionCount(2);
    assertThat(availability.review(countMismatch.paper(), List.of(countMismatch.session()),
        List.of(countMismatch.analysis())).availability())
        .isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);

    // 反例 5：题目树题数与会话不符
    LegacyPaper jsonMismatch = legacyPaper();
    jsonMismatch.session().setPaperJson(PaperTree.fromFlatQuestions(List.of(
        question(), question()), "试卷").toJson(mapper));
    assertThat(availability.review(jsonMismatch.paper(), List.of(jsonMismatch.session()),
        List.of(jsonMismatch.analysis())).availability())
        .isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);

    // 人工核对不写库：所有 legacy 试卷仍未回填任务身份，恢复计数仍为零
    for (LegacyPaper legacy : List.of(zero, two, noSummary, countMismatch, jsonMismatch)) {
      PracticePaperEntity after = papers.findById(legacy.paper().getId()).orElseThrow();
      assertThat(after.getAnalysisTaskId()).isNull();
      assertThat(after.getAnalysisRecoveryCount()).isZero();
    }
  }

  @Test
  @DisplayName("历史扫描卷两种重试均拒绝且不写库")
  void legacyScannedPaperRetriesRejectedWithoutWrites() {
    PracticePaperEntity paper = paper();
    paper.setRecognitionStatus(RecognitionStatus.READY);
    papers.saveAndFlush(paper);
    pages.saveAndFlush(page(paper.getId(), 1, PageStatus.FAILED));
    OwnerScope owner = mock(OwnerScope.class);
    when(owner.currentUserId()).thenReturn(42L);
    var service = new PaperRecognitionService(owner, papers, pages, null,
        mock(FileHashService.class), new ContentTypeDetectionService(), null,
        new PageImageNormalizer(), new PaperTableRegionDetector(), new PaperFigureCropResolver(),
        new PaperVisualBlockResolver(), new PaperMissingStemAssetResolver(),
        new PaperLayoutAssetResolver(), new PageRecognitionValidator(), new PageTextMerger(),
        List.of(), null, null, null, null, null, null, null, null, null, null, null, null, null, null,
        null, null, new PaperUploadProperties(), mapper);

    assertThatThrownBy(() -> service.retryPage(paper.getId(), 1, false))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("历史识别任务需要人工核对");
    assertThatThrownBy(() -> service.retryRecognition(paper.getId(), true))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("历史识别任务需要人工核对");

    PracticePaperEntity after = papers.findById(paper.getId()).orElseThrow();
    assertThat(after.getRecognitionStatus()).isEqualTo(RecognitionStatus.READY);
    assertThat(after.getRecognitionTaskId()).isNull();
    assertThat(after.getRecognitionRecoveryCount()).isZero();
    assertThat(pages.findByPaperIdOrderByPageNoAsc(paper.getId()).getFirst().getStatus())
        .isEqualTo(PageStatus.FAILED);
  }

  private record LegacyPaper(PracticePaperEntity paper, PracticeSessionEntity session,
      PaperAnalysisEntity analysis, PaperAssetEntity asset) {
  }

  private LegacyPaper legacyPaper() {
    PracticePaperEntity paper = paper();
    paper.setAnalysisStatus(AsyncTaskStatus.COMPLETED);
    paper.setAnalysisRecoveryCount(0);
    paper.setContentRevision(3L);
    papers.saveAndFlush(paper);
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setSessionId(id());
    // resume_id 是只读映射列：通过 resume 关联落库，再重新加载一次让 getResumeId() 有值
    session.setResume(paper);
    session.setOwnerId(42L);
    session.setSourceType("PAPER");
    session.setPaperContentRevision(3L);
    session.setTotalQuestions(1);
    session.setPaperJson(PaperTree.fromFlatQuestions(List.of(question()), "试卷").toJson(mapper));
    session = sessions.saveAndFlush(session);
    session = sessions.findBySessionId(session.getSessionId()).orElseThrow();
    PaperAnalysisEntity analysis = new PaperAnalysisEntity();
    analysis.setResume(paper);
    analysis.setPracticeSessionId(session.getSessionId());
    analysis.setQuestionCount(1);
    analysis.setSummary("完整摘要");
    context.getBean(ResumeAnalysisRepository.class).saveAndFlush(analysis);
    PaperAssetEntity asset = figure(paper.getId(), "legacy/" + id(), id());
    asset.setPageNo(1);
    assets.saveAndFlush(asset);
    return new LegacyPaper(paper, session, analysis, asset);
  }

  @Test
  @DisplayName("删页重排任一步失败均回滚，成功后历史会话仍能读已删页素材")
  void deletionRollbackAndHistoricalReadPreserveAssets() {
    PracticePaperEntity paper = paper();
    paper.setRecognitionStatus(RecognitionStatus.NEEDS_REVIEW);
    papers.saveAndFlush(paper);
    pages.saveAndFlush(page(paper.getId(), 1, PageStatus.READY));
    PaperPageEntity deleted = pages.saveAndFlush(page(paper.getId(), 2, PageStatus.READY));
    PaperPageEntity remaining = pages.saveAndFlush(page(paper.getId(), 3, PageStatus.READY));
    pages.saveAndFlush(page(paper.getId(), 1003, PageStatus.READY));
    PaperAssetEntity old = figure(paper.getId(), "historical/" + id(), id());
    old.setPageNo(2);
    old.setPageId(deleted.getId());
    assets.saveAndFlush(old);
    PaperAssetEntity shifted = figure(paper.getId(), "remaining/" + id(), id());
    shifted.setPageNo(3);
    shifted.setPageId(remaining.getId());
    assets.saveAndFlush(shifted);
    String candidate = "deleted/" + id();
    candidate(paper.getId(), 2, candidate);
    JdbcTemplate failing = mock(JdbcTemplate.class, delegatesTo(jdbc));
    doThrow(fault()).when(failing).update(eq("UPDATE paper_assets SET page_no = -page_no "
        + "WHERE paper_id = ? AND page_no > ?"), any(Object[].class));
    var broken = transactional(new PaperPageDeletionService(papers, pages, failing, mock(PaperContentGuard.class)));

    assertThatThrownBy(() -> broken.delete(paper.getId(), 2, 42L)).isInstanceOf(BusinessException.class);
    assertThat(pages.findByPaperIdOrderByPageNoAsc(paper.getId())).extracting(PaperPageEntity::getPageNo)
        .containsExactly(1, 2, 3, 1003);
    assertThat(assets.findById(old.getId()).orElseThrow().getStatus()).isEqualTo("ACTIVE");
    assertThat(jdbc.queryForObject("SELECT page_no FROM paper_recognition_object_candidates WHERE object_key = ?",
        Integer.class, candidate)).isEqualTo(2);

    PracticeSessionEntity historical = session();
    historical.setResume(paper);
    PaperNode material = new PaperNode("material", PaperNode.TYPE_MATERIAL, 1, 1, true,
        "材料", null, "正文", new PaperNode.PaperMeta(null, 0, null, List.of(old.getAssetKey()), null, null),
        null, null, List.of());
    historical.setPaperJson(new PaperTree(1, PaperNode.paper("root", "历史试卷", null, List.of(material))).toJson(mapper));
    sessions.saveAndFlush(historical);
    var healthy = transactional(new PaperPageDeletionService(papers, pages, jdbc, mock(PaperContentGuard.class)));
    healthy.delete(paper.getId(), 2, 42L);
    assertThat(pages.findByPaperIdOrderByPageNoAsc(paper.getId())).extracting(PaperPageEntity::getPageNo)
        .containsExactly(1, 2, 1002);
    assertThat(assets.findById(old.getId()).orElseThrow().getPageNo()).isNull();
    assertThat(assets.findById(old.getId()).orElseThrow().getStorageKey()).isEqualTo(old.getStorageKey());
    assertThat(assets.findById(shifted.getId()).orElseThrow().getPageId()).isEqualTo(remaining.getId());
    assertThat(assets.findById(shifted.getId()).orElseThrow().getPageNo()).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT state FROM paper_recognition_object_candidates WHERE object_key = ?",
        String.class, candidate)).isEqualTo("ORPHANED");
    FileStorageService storage = mock(FileStorageService.class);
    when(storage.downloadFile(old.getStorageKey())).thenReturn(new byte[] {1, 2});
    OwnerScope owner = mock(OwnerScope.class);
    when(owner.currentUserId()).thenReturn(42L);
    var assetService = new PaperAssetService(assets, storage, null, null, null);
    var reader = new SessionAssetReadService(sessions, owner, mapper,
        new PaperAssetAdapter(assetService, pages, null));
    assertThat(reader.readForCurrentUser(historical.getSessionId(), old.getAssetKey())).isEqualTo(new byte[] {1, 2});
  }

  @Test
  @DisplayName("同代并发切片上传后只发布一行，失败竞争者仅留下未引用候选")
  void concurrentTilePublicationIsIdempotent() throws Exception {
    PracticePaperEntity paper = paper();
    PaperPageEntity page = pages.saveAndFlush(page(paper.getId(), 1, PageStatus.READY));
    PaperAssetEntity parent = figure(paper.getId(), "parent/" + id(), id());
    parent.setKind("OPTION_ROW");
    parent.setRole("OPTIONS");
    parent.setPageId(page.getId());
    assets.saveAndFlush(parent);
    jdbc.update("INSERT INTO paper_recognition_object_candidates "
            + "(object_key,paper_id,recognition_task_id,recognition_attempt_id,owner_id,page_no,"
            + "page_attempt_id,sha256,content_length,verified,state,created_at) "
            + "VALUES (?,?,?,?,42,1,?,?,1,TRUE,'PUBLISHED',CURRENT_TIMESTAMP)",
        parent.getStorageKey(), paper.getId(), id(), id(), parent.getSourceAttemptId(), "a".repeat(64));
    FileStorageService storage = mock(FileStorageService.class);
    when(storage.sha256Hex(any())).thenAnswer(invocation -> HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(invocation.<byte[]>getArgument(0))));
    when(storage.generateStorageKey(anyString(), anyString(), anyString()))
        .thenAnswer(invocation -> "tile/" + id() + "-" + invocation.getArgument(2));
    CountDownLatch uploaded = new CountDownLatch(2);
    doAnswer(invocation -> {
      uploaded.countDown();
      assertThat(uploaded.await(10, TimeUnit.SECONDS)).isTrue();
      return invocation.getArgument(0);
    }).when(storage).uploadBytesAtKey(anyString(), any(), anyString(), anyString());
    var writer = new PaperOptionTileWriteService(assets, papers, storage, jdbc,
        transactional(new TransactionalExecutor()));
    String tileKey = parent.getAssetKey() + ":A";
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = workers.submit(() -> writer.save(paper.getId(), 1, tileKey, parent.getAssetKey(),
          new byte[] {1}, 0, 0, parent.getSourceAttemptId()));
      var second = workers.submit(() -> writer.save(paper.getId(), 1, tileKey, parent.getAssetKey(),
          new byte[] {1}, 0, 0, parent.getSourceAttemptId()));
      assertThat(first.get(20, TimeUnit.SECONDS).getId()).isEqualTo(second.get(20, TimeUnit.SECONDS).getId());
    }
    assertThat(assets.findByPaperIdAndParentKeyAndKindOrderByIdAsc(paper.getId(), parent.getAssetKey(), "OPTION_ITEM"))
        .hasSize(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM paper_recognition_object_candidates "
        + "WHERE paper_id = ? AND state = 'UPLOADED'", Long.class, paper.getId())).isEqualTo(1);
    assertThatThrownBy(() -> writer.save(paper.getId(), 1, tileKey, parent.getAssetKey(),
        new byte[] {2}, 0, 0, parent.getSourceAttemptId())).isInstanceOf(BusinessException.class);
  }

  private static void candidate(Long paperId, int pageNo, String objectKey) {
    jdbc.update("INSERT INTO paper_recognition_object_candidates "
            + "(object_key,paper_id,recognition_task_id,recognition_attempt_id,owner_id,page_no,"
            + "page_attempt_id,sha256,content_length,verified,state,created_at) "
            + "VALUES (?,?,?,?,42,?,?,?,1,TRUE,'UPLOADED',CURRENT_TIMESTAMP)",
        objectKey, paperId, id(), id(), pageNo, id(), "a".repeat(64));
  }

  @Test
  @DisplayName("真实隔离存储分页报告排除活动和孤儿登记键，空报告页也能继续")
  void unregisteredObjectReportPaginatesWithoutDeletingKnownObjects() {
    assertThat(System.getenv("APP_STORAGE_ENDPOINT")).isEqualTo("http://localhost:9000");
    assertThat(System.getenv("APP_STORAGE_BUCKET")).isEqualTo("smart-quiz-it");
    PracticePaperEntity paper = paper();
    String task = id();
    String prefix = "papers/" + paper.getId() + "/pages/" + task + "/";
    List<String> keys = List.of(prefix + "1-active", prefix + "2-orphan", prefix + "3-page",
        prefix + "4-failed-candidate", prefix + "5-unknown", prefix + "6-input-candidate");
    PaperAssetEntity active = figure(paper.getId(), keys.get(0), id());
    assets.saveAndFlush(active);
    PaperAssetEntity orphan = figure(paper.getId(), keys.get(1), id());
    orphan.setStatus("ORPHANED");
    orphan.setOrphanReason("SUPERSEDED");
    assets.saveAndFlush(orphan);
    PaperPageEntity page = page(paper.getId(), 1, PageStatus.READY);
    page.setImageKey(keys.get(2));
    pages.saveAndFlush(page);
    candidate(paper.getId(), 1, keys.get(3));
    jdbc.update("UPDATE paper_recognition_object_candidates SET state = 'FAILED' WHERE object_key = ?", keys.get(3));
    jdbc.update("INSERT INTO paper_input_object_candidates "
        + "(object_key, paper_id, input_task_id, attempt_id, sha256, content_length, verified, created_at) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", keys.get(5), paper.getId(), task, id(), "a".repeat(64),
        1L, false, LocalDateTime.now());
    try (var client = S3Client.builder().endpointOverride(URI.create(System.getenv("APP_STORAGE_ENDPOINT")))
        .region(Region.US_EAST_1).forcePathStyle(true)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
            System.getenv("APP_STORAGE_ACCESS_KEY"), System.getenv("APP_STORAGE_SECRET_KEY"))))
        .build()) {
      for (String key : keys) {
        client.putObject(PutObjectRequest.builder().bucket("smart-quiz-it").key(key).build(),
            RequestBody.fromBytes(new byte[] {1}));
      }
      StorageConfigProperties config = new StorageConfigProperties();
      config.setBucket("smart-quiz-it");
      FileStorageService storage = new FileStorageService(client, config);
      var reporter = new PaperAssetOrphanReportService(assets, jdbc, storage);
      var first = reporter.reportUnregistered(paper.getId(), task, null, 2);
      assertThat(first.objects()).isEmpty();
      assertThat(first.dryRun()).isTrue();
      assertThat(first.truncated()).isTrue();
      assertThat(first.nextCursor()).isNotBlank();
      var second = reporter.reportUnregistered(paper.getId(), task, first.nextCursor(), 2);
      assertThat(second.objects()).isEmpty();
      assertThat(second.nextCursor()).isNotBlank();
      var last = reporter.reportUnregistered(paper.getId(), task, second.nextCursor(), 2);
      assertThat(last.objects()).singleElement().satisfies(object -> {
        assertThat(object.objectKey()).isEqualTo(keys.get(4));
        assertThat(object.metadataComplete()).isFalse();
      });
      assertThat(last.truncated()).isFalse();
      assertThat(last.dryRun()).isTrue();
      assertThat(storage.listObjects(prefix, null, 100).objects()).hasSize(6);
    }
  }

  private static PracticePaperEntity paper() {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setOwnerId(42L);
    paper.setFileHash(id());
    paper.setOriginalFilename("fault-test.pdf");
    paper.setSourceType("PDF");
    return papers.saveAndFlush(paper);
  }

  private static PracticeSessionEntity session() {
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setSessionId(id());
    session.setOwnerId(42L);
    session.setStatus(PracticeSessionEntity.SessionStatus.COMPLETED);
    return sessions.saveAndFlush(session);
  }

  private static KnowledgeBaseEntity knowledgeBase() {
    KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
    kb.setFileHash(id());
    kb.setName("fault-test");
    kb.setOriginalFilename("fault-test.txt");
    kb.setUploadedAt(LocalDateTime.now());
    return knowledgeBases.saveAndFlush(kb);
  }

  private static PaperPageEntity page(Long paperId, int number, PageStatus status) {
    PaperPageEntity page = new PaperPageEntity();
    page.setPaperId(paperId);
    page.setPageNo(number);
    page.setSource(PageSource.TEXT);
    page.setStatus(status);
    page.setUpdatedAt(LocalDateTime.now());
    return page;
  }

  private static PaperPageEntity textPage(Long paperId) {
    PaperPageEntity page = page(paperId, 1, PageStatus.READY);
    page.setTextContent("可发布正文");
    return page;
  }

  private static PaperAssetEntity figure(Long paperId, String storageKey, String attempt) {
    PaperAssetEntity asset = new PaperAssetEntity();
    asset.setPaperId(paperId);
    asset.setPageNo(1);
    asset.setAssetKey("figure@" + attempt.replace("-", ""));
    asset.setSourceAttemptId(attempt);
    asset.setKind("FIGURE");
    asset.setRole("STEM");
    asset.setStorageKey(storageKey);
    asset.setContentSha256("a".repeat(64));
    asset.setContentLength(1L);
    return asset;
  }

  private static InterviewQuestionDTO question() {
    return new InterviewQuestionDTO(0, "题目", "math", "数学", null, null, null, null,
        false, null, "答案", List.of(), null, null, 5, "SHORT_ANSWER", List.of(),
        null, null, null, null, null, null, false);
  }

  private static BusinessException fault() {
    return new BusinessException(ErrorCode.INTERNAL_ERROR, "隔离测试注入发布故障");
  }

  private static String id() {
    return UUID.randomUUID().toString();
  }

  @SuppressWarnings("unchecked")
  private static <ServiceType> ServiceType transactional(ServiceType target) {
    TransactionInterceptor advice = new TransactionInterceptor();
    advice.setTransactionManager(context.getBean(PlatformTransactionManager.class));
    advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
    advice.afterPropertiesSet();
    ProxyFactory factory = new ProxyFactory(target);
    factory.setProxyTargetClass(true);
    factory.addAdvice(advice);
    return (ServiceType) factory.getProxy();
  }

  @EnableAutoConfiguration
  @EntityScan(basePackages = {"interview.guide.modules.practice.model", "interview.guide.modules.resume.model",
      "interview.guide.modules.knowledgebase.model", "interview.guide.modules.voiceinterview.model"})
  @EnableJpaRepositories(basePackages = {"interview.guide.modules.practice.repository",
      "interview.guide.modules.resume.repository", "interview.guide.modules.knowledgebase.repository",
      "interview.guide.modules.voiceinterview.repository"})
  static class JpaConfig {
  }
}
