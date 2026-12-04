package interview.guide.modules.resume.service;

import interview.guide.common.async.recovery.PaperInputRecoveryProperties;
import interview.guide.common.async.recovery.PaperRecognitionRecoveryProperties;
import interview.guide.common.async.recovery.QuestionGenRecoveryProperties;
import interview.guide.common.async.recovery.ResumeAnalysisRecoveryProperties;
import interview.guide.common.async.recovery.VectorizeRecoveryProperties;
import interview.guide.common.config.StorageConfigProperties;
import interview.guide.common.constant.AsyncTaskStreamConstants;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.infrastructure.redis.InterviewSessionCache;
import interview.guide.infrastructure.redis.RedisService;
import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.modules.interview.config.InterviewEvaluationRecoveryProperties;
import interview.guide.modules.interview.listener.EvaluateOutboxScheduler;
import interview.guide.modules.interview.listener.EvaluateRecoveryScheduler;
import interview.guide.modules.interview.listener.EvaluateStreamProducer;
import interview.guide.modules.interview.listener.InterviewQuestionGenStreamProducer;
import interview.guide.modules.interview.listener.QuestionGenRecoveryScheduler;
import interview.guide.modules.knowledgebase.listener.QuestionGenStreamProducer;
import interview.guide.modules.knowledgebase.listener.QuestionGenerationRecoveryScheduler;
import interview.guide.modules.knowledgebase.listener.VectorizeRecoveryScheduler;
import interview.guide.modules.knowledgebase.listener.VectorizeStreamProducer;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseQuestionEntity;
import interview.guide.modules.knowledgebase.model.QuestionGenStatus;
import interview.guide.modules.knowledgebase.model.QuestionGenerationConfig;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseQuestionRepository;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.service.QuestionGenerationStateService;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticeAnswerEntity;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.model.QuestionGenRequestSnapshot;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.practice.repository.InterviewAnswerRepository;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import interview.guide.modules.resume.listener.PaperExtractionRecoveryScheduler;
import interview.guide.modules.resume.listener.PaperExtractionStreamProducer;
import interview.guide.modules.resume.listener.PaperInputRecoveryScheduler;
import interview.guide.modules.resume.listener.PaperInputStreamProducer;
import interview.guide.modules.resume.listener.PaperRecognitionRecoveryScheduler;
import interview.guide.modules.resume.listener.PaperRecognitionStreamProducer;
import interview.guide.modules.resume.model.PageSource;
import interview.guide.modules.resume.model.PageStatus;
import interview.guide.modules.resume.model.PaperInputFileEntity;
import interview.guide.modules.resume.model.PaperPageEntity;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import interview.guide.modules.resume.repository.PaperInputFileRepository;
import interview.guide.modules.resume.repository.PaperPageRepository;
import interview.guide.modules.resume.repository.ResumeAnalysisRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.listener.VoiceEvaluateStreamProducer;
import interview.guide.modules.voiceinterview.model.OralPracticeMessageEntity;
import interview.guide.modules.voiceinterview.model.OralPracticeSessionEntity;
import interview.guide.modules.voiceinterview.model.VoiceEvaluationVersionEntity;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionStatus;
import interview.guide.modules.voiceinterview.repository.VoiceEvaluationVersionRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewEvaluationRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewMessageRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewSessionRepository;
import interview.guide.modules.voiceinterview.service.VoiceInterviewService;
import interview.guide.modules.auth.security.OwnerScope;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@Tag("postgres")
@DisplayName("八链路真实终止 worker、重启消费者与恢复调度器端到端验收")
class AsyncRecoveryWorkerKillPostgresE2ETest {

  private static ConfigurableApplicationContext context;
  private static JdbcTemplate jdbc;
  private static ObjectMapper mapper;
  private static RedissonClient redisson;
  private static RedisService redisService;
  private static S3Client s3Client;
  private static FileStorageService storageService;
  private static ResumeRepository papers;
  private static PaperPageRepository pages;
  private static PaperAssetRepository assets;
  private static PaperInputFileRepository inputFiles;
  private static ResumeAnalysisRepository analyses;
  private static InterviewSessionRepository sessions;
  private static InterviewAnswerRepository answers;
  private static InterviewSessionCache sessionCache;
  private static KnowledgeBaseRepository knowledgeBases;
  private static KnowledgeBaseQuestionRepository kbQuestions;
  private static VoiceInterviewSessionRepository voiceSessions;
  private static VoiceInterviewMessageRepository voiceMessages;
  private static VoiceEvaluationVersionRepository voiceVersions;

  private static PaperInputStreamProducer paperInputProducer;
  private static PaperInputRecoveryScheduler paperInputRecovery;
  private static PaperRecognitionStreamProducer recognitionProducer;
  private static PaperRecognitionRecoveryScheduler recognitionRecovery;
  private static PaperExtractionStreamProducer extractionProducer;
  private static PaperExtractionRecoveryScheduler extractionRecovery;
  private static InterviewQuestionGenStreamProducer questionGenProducer;
  private static QuestionGenRecoveryScheduler questionGenRecovery;
  private static EvaluateOutboxScheduler evaluateOutbox;
  private static EvaluateRecoveryScheduler evaluateRecovery;
  private static EvaluateStreamProducer evaluateProducer;
  private static VoiceEvaluateStreamProducer voiceEvaluateProducer;
  private static VoiceInterviewService voiceService;
  private static QuestionGenStreamProducer kbQuestionGenProducer;
  private static QuestionGenerationRecoveryScheduler kbQuestionGenRecovery;
  private static VectorizeStreamProducer vectorizeProducer;
  private static VectorizeRecoveryScheduler vectorizeRecovery;

  @TempDir
  Path tempDir;

  @BeforeAll
  static void startIsolatedControlPlane() {
    assertThat(System.getenv("GITHUB_ACTIONS")).isEqualTo("true");
    assertThat(System.getenv("RUNNER_ENVIRONMENT")).isEqualTo("github-hosted");
    assertThat(System.getenv("APP_IT_ISOLATED")).isEqualTo("true");
    assertThat(System.getenv("SPRING_DATASOURCE_URL"))
        .isEqualTo("jdbc:postgresql://localhost:5432/smart_quiz_it");
    assertThat(System.getenv("REDIS_HOST")).isEqualTo("localhost");
    assertThat(System.getenv("REDIS_PORT")).isEqualTo("6379");
    assertThat(System.getenv("REDIS_DATABASE")).isEqualTo("2");
    assertThat(System.getenv("APP_STORAGE_ENDPOINT")).isEqualTo("http://localhost:9000");
    assertThat(System.getenv("APP_STORAGE_BUCKET")).isEqualTo("smart-quiz-it");

    context = new SpringApplicationBuilder(ControlPlaneConfig.class)
        .web(WebApplicationType.NONE)
        .profiles("test", "it")
        .properties(
            "spring.autoconfigure.exclude=org.redisson.spring.starter.RedissonAutoConfigurationV4,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration")
        .run();

    jdbc = context.getBean(JdbcTemplate.class);
    assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("smart_quiz_it");
    mapper = context.getBean(ObjectMapper.class);
    redisson = context.getBean(RedissonClient.class);
    redisService = context.getBean(RedisService.class);
    s3Client = context.getBean(S3Client.class);
    storageService = context.getBean(FileStorageService.class);
    papers = context.getBean(ResumeRepository.class);
    pages = context.getBean(PaperPageRepository.class);
    assets = context.getBean(PaperAssetRepository.class);
    inputFiles = context.getBean(PaperInputFileRepository.class);
    analyses = context.getBean(ResumeAnalysisRepository.class);
    sessions = context.getBean(InterviewSessionRepository.class);
    answers = context.getBean(InterviewAnswerRepository.class);
    sessionCache = context.getBean(InterviewSessionCache.class);
    knowledgeBases = context.getBean(KnowledgeBaseRepository.class);
    kbQuestions = context.getBean(KnowledgeBaseQuestionRepository.class);
    voiceSessions = context.getBean(VoiceInterviewSessionRepository.class);
    voiceMessages = context.getBean(VoiceInterviewMessageRepository.class);
    voiceVersions = context.getBean(VoiceEvaluationVersionRepository.class);

    paperInputProducer = context.getBean(PaperInputStreamProducer.class);
    paperInputRecovery = context.getBean(PaperInputRecoveryScheduler.class);
    recognitionProducer = context.getBean(PaperRecognitionStreamProducer.class);
    recognitionRecovery = context.getBean(PaperRecognitionRecoveryScheduler.class);
    extractionProducer = context.getBean(PaperExtractionStreamProducer.class);
    extractionRecovery = context.getBean(PaperExtractionRecoveryScheduler.class);
    questionGenProducer = context.getBean(InterviewQuestionGenStreamProducer.class);
    questionGenRecovery = context.getBean(QuestionGenRecoveryScheduler.class);
    evaluateOutbox = context.getBean(EvaluateOutboxScheduler.class);
    evaluateRecovery = context.getBean(EvaluateRecoveryScheduler.class);
    evaluateProducer = context.getBean(EvaluateStreamProducer.class);
    voiceEvaluateProducer = context.getBean(VoiceEvaluateStreamProducer.class);
    voiceService = context.getBean(VoiceInterviewService.class);
    kbQuestionGenProducer = context.getBean(QuestionGenStreamProducer.class);
    kbQuestionGenRecovery = context.getBean(QuestionGenerationRecoveryScheduler.class);
    vectorizeProducer = context.getBean(VectorizeStreamProducer.class);
    vectorizeRecovery = context.getBean(VectorizeRecoveryScheduler.class);
  }

  @AfterAll
  static void stopIsolatedControlPlane() {
    if (context != null) {
      context.close();
    }
  }

  @Test
  @DisplayName("A 试卷输入强杀 worker 后恢复调度器重置并由新消费者完成，配额不双扣且下游投递成功")
  void linkA_paperInputWorkerKillRecoveryAndNoDoubleQuota() throws Exception {
    long ownerId = 100_000L + (System.nanoTime() % 1_000_000L);
    String taskId = id();
    String inputKey = "papers/e2e-input-" + taskId + ".pdf";
    byte[] pdfBytes = "%PDF-1.4 e2e".getBytes(StandardCharsets.UTF_8);
    s3Client.putObject(PutObjectRequest.builder().bucket("smart-quiz-it").key(inputKey).build(),
        RequestBody.fromBytes(pdfBytes));
    jdbc.update("INSERT INTO input_quota_cutover (id, active, baseline_date) VALUES (1, TRUE, DATE '2026-01-01') "
        + "ON CONFLICT (id) DO UPDATE SET active = TRUE, baseline_date = DATE '2026-01-01'");

    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setOwnerId(ownerId);
    paper.setFileHash(id());
    paper.setOriginalFilename("scan-input.pdf");
    paper.setSourceType("PDF");
    paper.setInputStatus(AsyncTaskStatus.PENDING);
    paper.setInputUploadStatus("UPLOADED");
    paper.setInputTaskId(taskId);
    paper.setInputBillingDate(LocalDate.now());
    paper.setInputUpdatedAt(LocalDateTime.now());
    paper = papers.saveAndFlush(paper);

    PaperInputFileEntity file = new PaperInputFileEntity();
    file.setPaperId(paper.getId());
    file.setSeq(1);
    file.setStorageKey(inputKey);
    file.setFilename("scan-input.pdf");
    file.setContentType("application/pdf");
    file.setSizeBytes((long) pdfBytes.length);
    inputFiles.saveAndFlush(file);

    resetStreamGroup(AsyncTaskStreamConstants.PAPER_INPUT_STREAM_KEY, AsyncTaskStreamConstants.PAPER_INPUT_GROUP_NAME);
    resetStreamGroup(AsyncTaskStreamConstants.PAPER_RECOGNITION_STREAM_KEY,
        AsyncTaskStreamConstants.PAPER_RECOGNITION_GROUP_NAME);
    assertThat(paperInputProducer.sendInputTask(paper.getId(), taskId)).isTrue();

    Path faultReady = tempDir.resolve("linkA-fault.ready");
    Path faultLog = tempDir.resolve("linkA-fault.log");
    Process worker1 = startWorker("A", "FAULT", faultReady, faultLog);
    Process worker2 = null;
    try {
      awaitReadyFile(faultReady, worker1, faultLog);
      Long paperId = paper.getId();
      PracticePaperEntity mid = papers.findById(paperId).orElseThrow();
      assertThat(mid.getInputStatus()).isEqualTo(AsyncTaskStatus.PROCESSING);
      String killedAttempt = mid.getInputAttemptId();
      assertThat(killedAttempt).isNotBlank();
      assertThat(pages.countByPaperId(paperId)).isZero();
      assertThat(jdbc.queryForObject("SELECT pages FROM input_quota_days WHERE owner_key = ? AND billing_date = ?",
          Integer.class, String.valueOf(ownerId), java.sql.Date.valueOf(mid.getInputBillingDate()))).isEqualTo(1);
      assertThat(redisService.streamPendingCount(
          AsyncTaskStreamConstants.PAPER_INPUT_STREAM_KEY,
          AsyncTaskStreamConstants.PAPER_INPUT_GROUP_NAME)).isGreaterThanOrEqualTo(1L);

      killForciblyAndWait(worker1);

      jdbc.update("UPDATE practice_papers SET input_updated_at = NOW() - INTERVAL '30 minutes' WHERE id = ?", paperId);
      paperInputRecovery.recoverStuckTasks();

      PracticePaperEntity recovered = papers.findById(paperId).orElseThrow();
      assertThat(recovered.getInputStatus()).isEqualTo(AsyncTaskStatus.PENDING);
      assertThat(recovered.getInputAttemptId()).isNull();
      assertThat(recovered.getInputRecoveryCount()).isEqualTo(1);

      Path healthyReady = tempDir.resolve("linkA-healthy.ready");
      Path healthyLog = tempDir.resolve("linkA-healthy.log");
      worker2 = startWorker("A", "HEALTHY", healthyReady, healthyLog);
      awaitReadyFile(healthyReady, worker2, healthyLog);
      awaitCondition(() -> papers.findById(paperId)
          .map(p -> p.getInputStatus() == AsyncTaskStatus.COMPLETED).orElse(false)
          && jdbc.queryForObject("SELECT delivered_at FROM paper_input_routes WHERE input_task_id = ?",
              Object.class, taskId) != null, worker2, healthyLog);

      PracticePaperEntity done = papers.findById(paperId).orElseThrow();
      assertThat(done.getInputStatus()).isEqualTo(AsyncTaskStatus.COMPLETED);
      assertThat(done.getInputAttemptId()).isNull();
      assertThat(done.getRecognitionStatus()).isEqualTo(RecognitionStatus.PENDING);
      assertThat(pages.countByPaperId(paperId)).isEqualTo(1L);
      assertThat(assets.findByPaperIdOrderByIdAsc(paperId)).hasSize(1);
      assertThat(jdbc.queryForObject("SELECT pages FROM input_quota_days WHERE owner_key = ? AND billing_date = ?",
          Integer.class, String.valueOf(ownerId), java.sql.Date.valueOf(done.getInputBillingDate()))).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM input_quota_ledger WHERE input_task_id = ?",
          Long.class, taskId)).isEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT delivered_at FROM paper_input_routes WHERE input_task_id = ?",
          Object.class, taskId)).isNotNull();
      assertThat(redisService.streamLen(AsyncTaskStreamConstants.PAPER_RECOGNITION_STREAM_KEY))
          .isGreaterThanOrEqualTo(1L);

      long pendingAfterDone = awaitPendingStable(
          AsyncTaskStreamConstants.PAPER_INPUT_STREAM_KEY,
          AsyncTaskStreamConstants.PAPER_INPUT_GROUP_NAME, 1L);
      assertThat(paperInputProducer.sendInputTask(paperId, taskId)).isTrue();
      awaitPendingStable(
          AsyncTaskStreamConstants.PAPER_INPUT_STREAM_KEY,
          AsyncTaskStreamConstants.PAPER_INPUT_GROUP_NAME, pendingAfterDone);
      assertThat(pages.countByPaperId(paperId)).isEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT pages FROM input_quota_days WHERE owner_key = ? AND billing_date = ?",
          Integer.class, String.valueOf(ownerId), java.sql.Date.valueOf(done.getInputBillingDate()))).isEqualTo(1);
    } finally {
      destroyQuietly(worker1);
      destroyQuietly(worker2);
    }
  }

  @Test
  @DisplayName("B 试卷识别强杀 worker 后保留已完成页并由新消费者恢复剩余页")
  void linkB_paperRecognitionWorkerKillPreservesReadyPageAndRecoversRemainingPage() throws Exception {
    String taskId = id();
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setOwnerId(42L);
    paper.setFileHash(id());
    paper.setOriginalFilename("two-page-scan.pdf");
    paper.setSourceType("PDF_SCAN");
    paper.setPageCount(2);
    paper.setRecognitionStatus(RecognitionStatus.PENDING);
    paper.setRecognitionTaskId(taskId);
    paper.setRecognitionTaskOwnerId(42L);
    paper.setRecognitionUpdatedAt(LocalDateTime.now());
    paper = papers.saveAndFlush(paper);

    byte[] jpeg = sampleJpegBytes();
    String key1 = "papers/" + paper.getId() + "/pages/1-" + id() + ".jpg";
    String key2 = "papers/" + paper.getId() + "/pages/2-" + id() + ".jpg";
    s3Client.putObject(PutObjectRequest.builder().bucket("smart-quiz-it").key(key1).build(),
        RequestBody.fromBytes(jpeg));
    s3Client.putObject(PutObjectRequest.builder().bucket("smart-quiz-it").key(key2).build(),
        RequestBody.fromBytes(jpeg));

    PaperPageEntity p1 = page(paper.getId(), 1, PageSource.IMAGE, PageStatus.PENDING, key1);
    PaperPageEntity p2 = page(paper.getId(), 2, PageSource.IMAGE, PageStatus.PENDING, key2);
    pages.saveAllAndFlush(List.of(p1, p2));

    resetStreamGroup(AsyncTaskStreamConstants.PAPER_RECOGNITION_STREAM_KEY,
        AsyncTaskStreamConstants.PAPER_RECOGNITION_GROUP_NAME);
    assertThat(recognitionProducer.sendRecognitionTask(paper.getId(), taskId)).isTrue();

    Path faultReady = tempDir.resolve("linkB-fault.ready");
    Path faultLog = tempDir.resolve("linkB-fault.log");
    Process worker1 = startWorker("B", "FAULT", faultReady, faultLog);
    Process worker2 = null;
    try {
      awaitReadyFile(faultReady, worker1, faultLog);
      Long paperId = paper.getId();
      awaitCondition(() -> pages.findByPaperIdAndPageNo(paperId, 1)
          .map(p -> p.getStatus() == PageStatus.READY).orElse(false), worker1, faultLog);

      PracticePaperEntity midPaper = papers.findById(paperId).orElseThrow();
      assertThat(midPaper.getRecognitionStatus()).isEqualTo(RecognitionStatus.PROCESSING);
      String killedAttempt = midPaper.getRecognitionAttemptId();
      assertThat(killedAttempt).isNotBlank();
      PaperPageEntity midPage1 = pages.findByPaperIdAndPageNo(paperId, 1).orElseThrow();
      PaperPageEntity midPage2 = pages.findByPaperIdAndPageNo(paperId, 2).orElseThrow();
      assertThat(midPage1.getStatus()).isEqualTo(PageStatus.READY);
      assertThat(midPage1.getAttempt()).isEqualTo(1);
      assertThat(midPage2.getStatus()).isEqualTo(PageStatus.PROCESSING);
      assertThat(redisService.streamPendingCount(
          AsyncTaskStreamConstants.PAPER_RECOGNITION_STREAM_KEY,
          AsyncTaskStreamConstants.PAPER_RECOGNITION_GROUP_NAME)).isGreaterThanOrEqualTo(1L);

      killForciblyAndWait(worker1);

      jdbc.update("UPDATE practice_papers SET recognition_updated_at = NOW() - INTERVAL '30 minutes' WHERE id = ?",
          paperId);
      recognitionRecovery.recoverStuckTasks();

      PracticePaperEntity resetPaper = papers.findById(paperId).orElseThrow();
      assertThat(resetPaper.getRecognitionStatus()).isEqualTo(RecognitionStatus.PENDING);
      assertThat(resetPaper.getRecognitionAttemptId()).isNull();
      assertThat(resetPaper.getRecognitionRecoveryCount()).isEqualTo(1);
      assertThat(pages.findByPaperIdAndPageNo(paperId, 1).orElseThrow().getStatus()).isEqualTo(PageStatus.READY);
      assertThat(pages.findByPaperIdAndPageNo(paperId, 2).orElseThrow().getStatus()).isEqualTo(PageStatus.PENDING);

      Path healthyReady = tempDir.resolve("linkB-healthy.ready");
      Path healthyLog = tempDir.resolve("linkB-healthy.log");
      worker2 = startWorker("B", "HEALTHY", healthyReady, healthyLog);
      awaitReadyFile(healthyReady, worker2, healthyLog);
      awaitCondition(() -> papers.findById(paperId)
          .map(p -> p.getRecognitionStatus() == RecognitionStatus.NEEDS_REVIEW).orElse(false), worker2, healthyLog);

      PracticePaperEntity done = papers.findById(paperId).orElseThrow();
      assertThat(done.getRecognitionStatus()).isEqualTo(RecognitionStatus.NEEDS_REVIEW);
      assertThat(done.getRecognitionAttemptId()).isNull();
      assertThat(done.getContentRevision()).isEqualTo(2L);
      PaperPageEntity finalPage1 = pages.findByPaperIdAndPageNo(paperId, 1).orElseThrow();
      PaperPageEntity finalPage2 = pages.findByPaperIdAndPageNo(paperId, 2).orElseThrow();
      assertThat(finalPage1.getStatus()).isEqualTo(PageStatus.READY);
      assertThat(finalPage1.getAttempt()).isEqualTo(1);
      assertThat(finalPage2.getStatus()).isEqualTo(PageStatus.READY);
      assertThat(finalPage2.getAttempt()).isEqualTo(1);
      assertThat(assets.findByPaperIdOrderByIdAsc(paperId)).hasSize(2);
      assertThat(jdbc.queryForObject(
          "SELECT COUNT(*) FROM paper_recognition_object_candidates WHERE paper_id = ? AND state = 'PUBLISHED'",
          Long.class, paperId)).isEqualTo(2L);
    } finally {
      destroyQuietly(worker1);
      destroyQuietly(worker2);
    }
  }

  @Test
  @DisplayName("C 试卷切题强杀 worker 后无孤儿会话，恢复后原子生成单份会话与摘要")
  void linkC_paperExtractionWorkerKillRollsBackAndRecoversSingleSession() throws Exception {
    String taskId = id();
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setOwnerId(42L);
    paper.setFileHash(id());
    paper.setOriginalFilename("extract-e2e.pdf");
    paper.setSourceType("PDF_SCAN");
    paper.setPageCount(1);
    paper.setResumeText("1. 下列关于事务隔离级别的说法正确的是？");
    paper.setRecognitionStatus(RecognitionStatus.EXTRACTING);
    paper.setAnalysisStatus(AsyncTaskStatus.PENDING);
    paper.setAnalysisTaskId(taskId);
    paper.setAnalysisUpdatedAt(LocalDateTime.now());
    paper = papers.saveAndFlush(paper);
    pages.saveAndFlush(page(paper.getId(), 1, PageSource.TEXT, PageStatus.READY, null));

    resetStreamGroup(AsyncTaskStreamConstants.PAPER_EXTRACT_STREAM_KEY,
        AsyncTaskStreamConstants.PAPER_EXTRACT_GROUP_NAME);
    assertThat(extractionProducer.sendExtractTask(paper.getId(), taskId)).isTrue();

    Path faultReady = tempDir.resolve("linkC-fault.ready");
    Path faultLog = tempDir.resolve("linkC-fault.log");
    Process worker1 = startWorker("C", "FAULT", faultReady, faultLog);
    Process worker2 = null;
    try {
      awaitReadyFile(faultReady, worker1, faultLog);
      Long paperId = paper.getId();
      PracticePaperEntity mid = papers.findById(paperId).orElseThrow();
      assertThat(mid.getAnalysisStatus()).isEqualTo(AsyncTaskStatus.PROCESSING);
      assertThat(mid.getAnalysisAttemptId()).isNotBlank();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE analysis_task_id = ?",
          Long.class, taskId)).isZero();
      assertThat(redisService.streamPendingCount(
          AsyncTaskStreamConstants.PAPER_EXTRACT_STREAM_KEY,
          AsyncTaskStreamConstants.PAPER_EXTRACT_GROUP_NAME)).isGreaterThanOrEqualTo(1L);

      killForciblyAndWait(worker1);

      jdbc.update("UPDATE practice_papers SET analysis_updated_at = NOW() - INTERVAL '30 minutes' WHERE id = ?", paperId);
      extractionRecovery.recoverStuckTasks();

      PracticePaperEntity reset = papers.findById(paperId).orElseThrow();
      assertThat(reset.getAnalysisStatus()).isEqualTo(AsyncTaskStatus.PENDING);
      assertThat(reset.getAnalysisAttemptId()).isNull();
      assertThat(reset.getAnalysisRecoveryCount()).isEqualTo(1);

      Path healthyReady = tempDir.resolve("linkC-healthy.ready");
      Path healthyLog = tempDir.resolve("linkC-healthy.log");
      worker2 = startWorker("C", "HEALTHY", healthyReady, healthyLog);
      awaitReadyFile(healthyReady, worker2, healthyLog);
      awaitCondition(() -> papers.findById(paperId)
          .map(p -> p.getAnalysisStatus() == AsyncTaskStatus.COMPLETED).orElse(false), worker2, healthyLog);

      PracticePaperEntity done = papers.findById(paperId).orElseThrow();
      assertThat(done.getAnalysisStatus()).isEqualTo(AsyncTaskStatus.COMPLETED);
      assertThat(done.getRecognitionStatus()).isEqualTo(RecognitionStatus.READY);
      assertThat(done.getAnalysisAttemptId()).isNull();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE analysis_task_id = ?",
          Long.class, taskId)).isEqualTo(1L);
      String createdSessionId = jdbc.queryForObject(
          "SELECT session_id FROM practice_sessions WHERE analysis_task_id = ?", String.class, taskId);
      assertThat(analyses.findByResumeIdOrderByAnalyzedAtDesc(paperId)).singleElement()
          .satisfies(summary -> assertThat(summary.getPracticeSessionId()).isEqualTo(createdSessionId));

      long pendingAfterDone = awaitPendingStable(
          AsyncTaskStreamConstants.PAPER_EXTRACT_STREAM_KEY,
          AsyncTaskStreamConstants.PAPER_EXTRACT_GROUP_NAME, 1L);
      assertThat(extractionProducer.sendExtractTask(paperId, taskId)).isTrue();
      awaitPendingStable(
          AsyncTaskStreamConstants.PAPER_EXTRACT_STREAM_KEY,
          AsyncTaskStreamConstants.PAPER_EXTRACT_GROUP_NAME, pendingAfterDone);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM practice_sessions WHERE analysis_task_id = ?",
          Long.class, taskId)).isEqualTo(1L);
    } finally {
      destroyQuietly(worker1);
      destroyQuietly(worker2);
    }
  }

  @Test
  @DisplayName("D 面试出题强杀 worker 后恢复调度器补投，新消费者落库并刷新 Redis 缓存")
  void linkD_interviewQuestionGenWorkerKillRecoversAndPopulatesCache() throws Exception {
    PracticeSessionEntity session = new PracticeSessionEntity();
    String sessionId = id();
    session.setSessionId(sessionId);
    session.setOwnerId(42L);
    session.setStatus(PracticeSessionEntity.SessionStatus.CREATED);
    session.setQuestionStatus(AsyncTaskStatus.PENDING);
    session.setQuestionUpdatedAt(LocalDateTime.now());
    session.setQuestionGenRequestJson(mapper.writeValueAsString(
        new QuestionGenRequestSnapshot("", null, "mysql", "mid", 1, List.of(), null, "dashscope")));
    sessions.saveAndFlush(session);

    resetStreamGroup(AsyncTaskStreamConstants.INTERVIEW_QUESTION_GEN_STREAM_KEY,
        AsyncTaskStreamConstants.INTERVIEW_QUESTION_GEN_GROUP_NAME);
    assertThat(questionGenProducer.sendQuestionGenTask(sessionId)).isTrue();

    Path faultReady = tempDir.resolve("linkD-fault.ready");
    Path faultLog = tempDir.resolve("linkD-fault.log");
    Process worker1 = startWorker("D", "FAULT", faultReady, faultLog);
    Process worker2 = null;
    try {
      awaitReadyFile(faultReady, worker1, faultLog);
      PracticeSessionEntity mid = sessions.findBySessionId(sessionId).orElseThrow();
      assertThat(mid.getQuestionStatus()).isEqualTo(AsyncTaskStatus.PROCESSING);
      String killedAttempt = mid.getQuestionAttemptId();
      assertThat(killedAttempt).isNotBlank();
      assertThat(mid.getPaperJson()).isNull();
      assertThat(redisService.streamPendingCount(
          AsyncTaskStreamConstants.INTERVIEW_QUESTION_GEN_STREAM_KEY,
          AsyncTaskStreamConstants.INTERVIEW_QUESTION_GEN_GROUP_NAME)).isGreaterThanOrEqualTo(1L);

      killForciblyAndWait(worker1);

      jdbc.update("UPDATE practice_sessions SET question_updated_at = NOW() - INTERVAL '30 minutes' "
          + "WHERE session_id = ?", sessionId);
      questionGenRecovery.recoverStuckTasks();

      PracticeSessionEntity reset = sessions.findBySessionId(sessionId).orElseThrow();
      assertThat(reset.getQuestionStatus()).isEqualTo(AsyncTaskStatus.PENDING);
      assertThat(reset.getQuestionAttemptId()).isNull();
      assertThat(reset.getQuestionRecoveryCount()).isEqualTo(1);

      Path healthyReady = tempDir.resolve("linkD-healthy.ready");
      Path healthyLog = tempDir.resolve("linkD-healthy.log");
      worker2 = startWorker("D", "HEALTHY", healthyReady, healthyLog);
      awaitReadyFile(healthyReady, worker2, healthyLog);
      awaitCondition(() -> sessions.findBySessionId(sessionId)
          .map(s -> s.getQuestionStatus() == AsyncTaskStatus.COMPLETED).orElse(false)
          && sessionCache.getSession(sessionId).isPresent(), worker2, healthyLog);

      PracticeSessionEntity done = sessions.findBySessionId(sessionId).orElseThrow();
      assertThat(done.getQuestionStatus()).isEqualTo(AsyncTaskStatus.COMPLETED);
      assertThat(done.getQuestionAttemptId()).isNull();
      assertThat(done.getTotalQuestions()).isEqualTo(1);
      assertThat(PaperTree.parse(mapper, done.getPaperJson()).flattenQuestions()).hasSize(1);
      assertThat(sessionCache.getSession(sessionId)).isPresent();
      assertThat(sessions.completeQuestionGenIfProcessing(sessionId, killedAttempt, "{}", 9, LocalDateTime.now()))
          .isZero();
    } finally {
      destroyQuietly(worker1);
      destroyQuietly(worker2);
    }
  }

  @Test
  @DisplayName("E 面试评分经 Outbox 投递并强杀 worker，恢复后不重复写错题事件")
  void linkE_interviewEvaluateOutboxAndWorkerKillRecoversWithoutDuplicateWrongQuestion() throws Exception {
    long ownerId = 200_000L + (System.nanoTime() % 1_000_000L);
    String sessionId = id();
    String taskId = id();
    InterviewQuestionDTO question = sampleQuestion(0);
    PaperTree tree = PaperTree.fromFlatQuestions(List.of(question), "数据库");

    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setSessionId(sessionId);
    session.setOwnerId(ownerId);
    session.setSourceType("QUIZ");
    session.setSkillId("mysql");
    session.setStatus(PracticeSessionEntity.SessionStatus.COMPLETED);
    session.setEvaluateStatus(AsyncTaskStatus.PENDING);
    session.setEvaluateTaskId(taskId);
    session.setEvaluateTaskOwnerId(ownerId);
    session.setTotalQuestions(1);
    session.setPaperJson(tree.toJson(mapper));
    session = sessions.saveAndFlush(session);

    PracticeAnswerEntity answer = new PracticeAnswerEntity();
    answer.setSession(session);
    answer.setQuestionIndex(0);
    answer.setQuestion(question.question());
    answer.setCategory(question.category());
    answer.setUserAnswer("B");
    answers.saveAndFlush(answer);

    jdbc.update("INSERT INTO interview_evaluation_outbox (session_id, evaluate_task_id, created_at, delivered_at) "
        + "VALUES (?, ?, CURRENT_TIMESTAMP, NULL)", sessionId, taskId);

    resetStreamGroup(AsyncTaskStreamConstants.INTERVIEW_EVALUATE_STREAM_KEY,
        AsyncTaskStreamConstants.INTERVIEW_EVALUATE_GROUP_NAME);
    evaluateOutbox.dispatchPending();
    assertThat(jdbc.queryForObject("SELECT delivered_at FROM interview_evaluation_outbox "
        + "WHERE session_id = ? AND evaluate_task_id = ?", Object.class, sessionId, taskId)).isNotNull();

    Path faultReady = tempDir.resolve("linkE-fault.ready");
    Path faultLog = tempDir.resolve("linkE-fault.log");
    Process worker1 = startWorker("E", "FAULT", faultReady, faultLog);
    Process worker2 = null;
    try {
      awaitReadyFile(faultReady, worker1, faultLog);
      PracticeSessionEntity mid = sessions.findBySessionId(sessionId).orElseThrow();
      assertThat(mid.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.PROCESSING);
      assertThat(mid.getEvaluateExecutionCount()).isEqualTo(1);
      assertThat(mid.getOverallScore()).isNull();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wrong_question_attempt_events WHERE session_id = ?",
          Long.class, sessionId)).isZero();
      assertThat(redisService.streamPendingCount(
          AsyncTaskStreamConstants.INTERVIEW_EVALUATE_STREAM_KEY,
          AsyncTaskStreamConstants.INTERVIEW_EVALUATE_GROUP_NAME)).isGreaterThanOrEqualTo(1L);

      killForciblyAndWait(worker1);

      jdbc.update("UPDATE practice_sessions SET evaluate_heartbeat_at = NOW() - INTERVAL '30 minutes' "
          + "WHERE session_id = ?", sessionId);
      evaluateRecovery.recoverStuckTasks();

      PracticeSessionEntity reset = sessions.findBySessionId(sessionId).orElseThrow();
      assertThat(reset.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.PENDING);
      assertThat(reset.getEvaluateAttemptId()).isNull();

      Path healthyReady = tempDir.resolve("linkE-healthy.ready");
      Path healthyLog = tempDir.resolve("linkE-healthy.log");
      worker2 = startWorker("E", "HEALTHY", healthyReady, healthyLog);
      awaitReadyFile(healthyReady, worker2, healthyLog);
      awaitCondition(() -> sessions.findBySessionId(sessionId)
          .map(s -> s.getEvaluateStatus() == AsyncTaskStatus.COMPLETED).orElse(false), worker2, healthyLog);

      PracticeSessionEntity done = sessions.findBySessionId(sessionId).orElseThrow();
      assertThat(done.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.COMPLETED);
      assertThat(done.getEvaluateExecutionCount()).isEqualTo(2);
      assertThat(done.getStatus()).isEqualTo(PracticeSessionEntity.SessionStatus.EVALUATED);
      assertThat(done.getOverallScore()).isEqualTo(0);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wrong_question_attempt_events WHERE session_id = ?",
          Long.class, sessionId)).isEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wrong_questions WHERE owner_id = ?",
          Long.class, ownerId)).isEqualTo(1L);
    } finally {
      destroyQuietly(worker1);
      destroyQuietly(worker2);
    }
  }

  @Test
  @DisplayName("F 语音评估强杀 worker 后保留历史版本，超时转失败并经 PENDING 恢复写出新版本")
  void linkF_voiceEvaluateWorkerKillPreservesHistoricalVersionAndRecovers() throws Exception {
    OralPracticeSessionEntity session = OralPracticeSessionEntity.builder()
        .userId("42")
        .roleType("backend")
        .skillId("java-backend")
        .status(VoiceInterviewSessionStatus.COMPLETED)
        .evaluateStatus(AsyncTaskStatus.PENDING)
        .evaluateCompletedAttemptId("prev-attempt")
        .build();
    session = voiceSessions.saveAndFlush(session);

    VoiceEvaluationVersionEntity previous = new VoiceEvaluationVersionEntity();
    previous.setSessionId(session.getId());
    previous.setAttemptId("prev-attempt");
    previous.setResultJson("{\"overallFeedback\":\"历史版本\"}");
    voiceVersions.saveAndFlush(previous);

    OralPracticeMessageEntity message = OralPracticeMessageEntity.builder()
        .sessionId(session.getId())
        .messageType("DIALOGUE")
        .phase(OralPracticeSessionEntity.InterviewPhase.TECH)
        .aiGeneratedText("请解释事务隔离级别")
        .userRecognizedText("可重复读可以避免不可重复读")
        .sequenceNum(1)
        .build();
    voiceMessages.saveAndFlush(message);

    resetStreamGroup(AsyncTaskStreamConstants.VOICE_EVALUATE_STREAM_KEY,
        AsyncTaskStreamConstants.VOICE_EVALUATE_GROUP_NAME);
    voiceEvaluateProducer.sendEvaluateTask(String.valueOf(session.getId()));

    Path faultReady = tempDir.resolve("linkF-fault.ready");
    Path faultLog = tempDir.resolve("linkF-fault.log");
    Process worker1 = startWorker("F", "FAULT", faultReady, faultLog);
    Process worker2 = null;
    try {
      awaitReadyFile(faultReady, worker1, faultLog);
      Long sessionId = session.getId();
      OralPracticeSessionEntity mid = voiceSessions.findById(sessionId).orElseThrow();
      assertThat(mid.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.PROCESSING);
      String killedAttempt = mid.getEvaluateAttemptId();
      assertThat(killedAttempt).isNotBlank();
      assertThat(mid.getEvaluateCompletedAttemptId()).isEqualTo("prev-attempt");
      assertThat(voiceVersions.findBySessionIdAndAttemptId(sessionId, "prev-attempt")).isPresent();
      assertThat(redisService.streamPendingCount(
          AsyncTaskStreamConstants.VOICE_EVALUATE_STREAM_KEY,
          AsyncTaskStreamConstants.VOICE_EVALUATE_GROUP_NAME)).isGreaterThanOrEqualTo(1L);

      killForciblyAndWait(worker1);

      jdbc.update("UPDATE oral_practice_sessions SET updated_at = NOW() - INTERVAL '35 minutes' WHERE id = ?",
          sessionId);
      assertThat(voiceService.cleanupStaleSessions()).isEqualTo(1);
      OralPracticeSessionEntity timedOut = voiceSessions.findById(sessionId).orElseThrow();
      assertThat(timedOut.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.FAILED);
      assertThat(timedOut.getEvaluateCompletedAttemptId()).isEqualTo("prev-attempt");

      voiceService.triggerEvaluation(sessionId);
      jdbc.update("UPDATE oral_practice_sessions SET updated_at = NOW() - INTERVAL '5 minutes' WHERE id = ?",
          sessionId);
      assertThat(voiceService.cleanupStaleSessions()).isGreaterThanOrEqualTo(1);

      Path healthyReady = tempDir.resolve("linkF-healthy.ready");
      Path healthyLog = tempDir.resolve("linkF-healthy.log");
      worker2 = startWorker("F", "HEALTHY", healthyReady, healthyLog);
      awaitReadyFile(healthyReady, worker2, healthyLog);
      awaitCondition(() -> voiceSessions.findById(sessionId)
          .map(s -> s.getEvaluateStatus() == AsyncTaskStatus.COMPLETED).orElse(false), worker2, healthyLog);

      OralPracticeSessionEntity done = voiceSessions.findById(sessionId).orElseThrow();
      assertThat(done.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.COMPLETED);
      assertThat(done.getEvaluateCompletedAttemptId()).isNotBlank()
          .isNotEqualTo("prev-attempt")
          .isNotEqualTo(killedAttempt);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM voice_evaluation_versions WHERE session_id = ?",
          Long.class, sessionId)).isEqualTo(2L);
      assertThat(voiceVersions.findById(previous.getId()).orElseThrow().getResultJson())
          .isEqualTo("{\"overallFeedback\":\"历史版本\"}");
      assertThat(voiceVersions.findBySessionIdAndAttemptId(sessionId, done.getEvaluateCompletedAttemptId()))
          .isPresent();
    } finally {
      destroyQuietly(worker1);
      destroyQuietly(worker2);
    }
  }

  @Test
  @DisplayName("G 资料出题强杀 worker 后保留历史题目，恢复后只追加一份新题")
  void linkG_kbQuestionGenWorkerKillPreservesHistoricalAndAppendsOnce() throws Exception {
    String taskId = id();
    KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
    kb.setOwnerId(42L);
    kb.setFileHash(id());
    kb.setName("e2e-kb-qgen");
    kb.setOriginalFilename("qgen.txt");
    kb.setUploadedAt(LocalDateTime.now());
    kb.setVectorStatus(VectorStatus.COMPLETED);
    kb.setQuestionGenStatus(QuestionGenStatus.QUEUED);
    kb.setQuestionGenTaskId(taskId);
    kb.setQuestionGenConfig(mapper.writeValueAsString(new QuestionGenerationConfig("mid", 1, 0, 1, "dashscope")));
    kb.setQuestionGenUpdatedAt(LocalDateTime.now());
    kb = knowledgeBases.saveAndFlush(kb);

    KnowledgeBaseQuestionEntity historical = new KnowledgeBaseQuestionEntity();
    historical.setKnowledgeBase(kb);
    historical.setQuestion("历史题目");
    kbQuestions.saveAndFlush(historical);

    resetStreamGroup(AsyncTaskStreamConstants.KB_QUESTION_GEN_STREAM_KEY,
        AsyncTaskStreamConstants.KB_QUESTION_GEN_GROUP_NAME);
    assertThat(kbQuestionGenProducer.sendGenerateTask(kb.getId(), taskId)).isTrue();

    Path faultReady = tempDir.resolve("linkG-fault.ready");
    Path faultLog = tempDir.resolve("linkG-fault.log");
    Process worker1 = startWorker("G", "FAULT", faultReady, faultLog);
    Process worker2 = null;
    try {
      awaitReadyFile(faultReady, worker1, faultLog);
      Long kbId = kb.getId();
      KnowledgeBaseEntity mid = knowledgeBases.findById(kbId).orElseThrow();
      assertThat(mid.getQuestionGenStatus()).isEqualTo(QuestionGenStatus.PROCESSING);
      assertThat(kbQuestions.countByKnowledgeBase_Id(kbId)).isEqualTo(1L);
      assertThat(redisService.streamPendingCount(
          AsyncTaskStreamConstants.KB_QUESTION_GEN_STREAM_KEY,
          AsyncTaskStreamConstants.KB_QUESTION_GEN_GROUP_NAME)).isGreaterThanOrEqualTo(1L);

      killForciblyAndWait(worker1);

      jdbc.update("UPDATE knowledge_bases SET question_gen_updated_at = NOW() - INTERVAL '25 minutes' WHERE id = ?",
          kbId);
      kbQuestionGenRecovery.recoverStaleTasks();

      KnowledgeBaseEntity reset = knowledgeBases.findById(kbId).orElseThrow();
      assertThat(reset.getQuestionGenStatus()).isEqualTo(QuestionGenStatus.QUEUED);

      Path healthyReady = tempDir.resolve("linkG-healthy.ready");
      Path healthyLog = tempDir.resolve("linkG-healthy.log");
      worker2 = startWorker("G", "HEALTHY", healthyReady, healthyLog);
      awaitReadyFile(healthyReady, worker2, healthyLog);
      awaitCondition(() -> knowledgeBases.findById(kbId)
          .map(k -> k.getQuestionGenStatus() == QuestionGenStatus.COMPLETED).orElse(false), worker2, healthyLog);

      KnowledgeBaseEntity done = knowledgeBases.findById(kbId).orElseThrow();
      assertThat(done.getQuestionGenStatus()).isEqualTo(QuestionGenStatus.COMPLETED);
      assertThat(kbQuestions.countByKnowledgeBase_Id(kbId)).isEqualTo(2L);
      assertThat(kbQuestions.findById(historical.getId()).orElseThrow().getQuestion()).isEqualTo("历史题目");
    } finally {
      destroyQuietly(worker1);
      destroyQuietly(worker2);
    }
  }

  @Test
  @DisplayName("H 知识库向量化强杀 worker 后旧向量保留，恢复完成后替换正式向量并清理临时向量")
  void linkH_kbVectorizeWorkerKillPreservesOldVectorsAndRecovers() throws Exception {
    byte[] kbBytes = ("事务隔离级别包括读未提交、读已提交、可重复读与串行化。".repeat(3))
        .getBytes(StandardCharsets.UTF_8);
    String storageKey = storageService.uploadBytes(kbBytes, "kb-e2e.txt", "text/plain", "knowledgebases/e2e");

    KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
    kb.setOwnerId(42L);
    kb.setFileHash(id());
    kb.setName("e2e-vector-kb");
    kb.setOriginalFilename("kb-e2e.txt");
    kb.setStorageKey(storageKey);
    kb.setUploadedAt(LocalDateTime.now());
    kb.setVectorStatus(VectorStatus.PENDING);
    kb.setVectorUpdatedAt(LocalDateTime.now());
    kb = knowledgeBases.saveAndFlush(kb);
    Long kbId = kb.getId();

    String oldVectorId = id();
    jdbc.update("INSERT INTO vector_store (id, content, metadata) VALUES (?::uuid, 'old-official-vector', ?::json)",
        oldVectorId, mapper.writeValueAsString(java.util.Map.of("kb_id", String.valueOf(kbId))));

    // 另一个知识库已发布的正式向量：本次恢复与晋升不得波及它
    KnowledgeBaseEntity otherKb = new KnowledgeBaseEntity();
    otherKb.setOwnerId(42L);
    otherKb.setFileHash(id());
    otherKb.setName("e2e-vector-kb-other");
    otherKb.setOriginalFilename("kb-other.txt");
    otherKb.setUploadedAt(LocalDateTime.now());
    otherKb.setVectorStatus(VectorStatus.COMPLETED);
    otherKb = knowledgeBases.saveAndFlush(otherKb);
    String otherVectorId = id();
    jdbc.update("INSERT INTO vector_store (id, content, metadata) VALUES (?::uuid, 'other-official-vector', ?::json)",
        otherVectorId, mapper.writeValueAsString(java.util.Map.of("kb_id", String.valueOf(otherKb.getId()))));

    resetStreamGroup(AsyncTaskStreamConstants.KB_VECTORIZE_STREAM_KEY,
        AsyncTaskStreamConstants.KB_VECTORIZE_GROUP_NAME);
    assertThat(vectorizeProducer.sendVectorizeTask(kbId)).isTrue();

    Path faultReady = tempDir.resolve("linkH-fault.ready");
    Path faultLog = tempDir.resolve("linkH-fault.log");
    Process worker1 = startWorker("H", "FAULT", faultReady, faultLog);
    Process worker2 = null;
    try {
      awaitReadyFile(faultReady, worker1, faultLog);
      KnowledgeBaseEntity mid = knowledgeBases.findById(kbId).orElseThrow();
      assertThat(mid.getVectorStatus()).isEqualTo(VectorStatus.PROCESSING);
      String killedJobId = mid.getVectorJobId();
      assertThat(killedJobId).isNotBlank();
      assertThat(jdbc.queryForObject("SELECT content FROM vector_store WHERE id = ?::uuid",
          String.class, oldVectorId)).isEqualTo("old-official-vector");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, killedJobId)).isGreaterThanOrEqualTo(1L);
      assertThat(redisService.streamPendingCount(
          AsyncTaskStreamConstants.KB_VECTORIZE_STREAM_KEY,
          AsyncTaskStreamConstants.KB_VECTORIZE_GROUP_NAME)).isGreaterThanOrEqualTo(1L);

      killForciblyAndWait(worker1);

      // 被强杀的 worker 来不及清理自己写入的临时向量：它们仍留在 vector_store 里等待接管方清理
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, killedJobId)).isGreaterThanOrEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_target_id' = ?",
          Long.class, String.valueOf(kbId))).isGreaterThanOrEqualTo(1L);

      jdbc.update("UPDATE knowledge_bases SET vector_updated_at = NOW() - INTERVAL '30 minutes' WHERE id = ?", kbId);
      vectorizeRecovery.recoverStuckTasks();

      KnowledgeBaseEntity reset = knowledgeBases.findById(kbId).orElseThrow();
      assertThat(reset.getVectorStatus()).isEqualTo(VectorStatus.PENDING);
      assertThat(reset.getVectorAttemptId()).isNull();
      assertThat(reset.getVectorRecoveryCount()).isEqualTo(1);

      Path healthyReady = tempDir.resolve("linkH-healthy.ready");
      Path healthyLog = tempDir.resolve("linkH-healthy.log");
      worker2 = startWorker("H", "HEALTHY", healthyReady, healthyLog);
      awaitReadyFile(healthyReady, worker2, healthyLog);
      awaitCondition(() -> knowledgeBases.findById(kbId)
          .map(k -> k.getVectorStatus() == VectorStatus.COMPLETED).orElse(false), worker2, healthyLog);

      KnowledgeBaseEntity done = knowledgeBases.findById(kbId).orElseThrow();
      assertThat(done.getVectorStatus()).isEqualTo(VectorStatus.COMPLETED);
      assertThat(done.getVectorAttemptId()).isNull();
      assertThat(done.getVectorJobId()).isNotBlank().isNotEqualTo(killedJobId);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_id' = ?",
          Long.class, String.valueOf(kbId))).isEqualTo(done.getChunkCount().longValue());
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE id = ?::uuid",
          Long.class, oldVectorId)).isZero();
      // 按批准方案 §9.3/P4：强杀残留的非当前 job 临时向量必须在对账/激活后清理完毕，不得永久孤立在 vector_store
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_target_id' = ?",
          Long.class, String.valueOf(kbId))).isZero();
      // 被强杀任务的临时向量必须按 job 精确清掉，不能只靠 kb_target_id 汇总判断
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_vector_job_id' = ?",
          Long.class, killedJobId)).isZero();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_id' LIKE ?",
          Long.class, "pending:" + kbId + ":%")).isZero();
      // 新版本已成为唯一正式向量，且不再带临时标记
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE metadata->>'kb_id' = ? "
              + "AND metadata->>'kb_target_id' IS NULL AND metadata->>'kb_vector_job_id' IS NULL",
          Long.class, String.valueOf(kbId))).isEqualTo(done.getChunkCount().longValue());
      // 其他知识库已发布的正式向量不受影响
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vector_store WHERE id = ?::uuid",
          Long.class, otherVectorId)).isEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT content FROM vector_store WHERE id = ?::uuid",
          String.class, otherVectorId)).isEqualTo("other-official-vector");
    } finally {
      destroyQuietly(worker1);
      destroyQuietly(worker2);
    }
  }

  private void resetStreamGroup(String streamKey, String groupName) {
    redisson.getKeys().delete(streamKey);
    redisService.createStreamGroup(streamKey, groupName);
  }

  private Process startWorker(String link, String mode, Path readyFile, Path logFile) throws IOException {
    Files.deleteIfExists(readyFile);
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    String classpath = System.getProperty("java.class.path");
    ProcessBuilder pb = new ProcessBuilder(
        javaBin,
        "-Xmx512m",
        "-cp",
        classpath,
        AsyncRecoveryWorkerProcessMain.class.getName(),
        link,
        mode,
        readyFile.toString());
    pb.redirectErrorStream(true);
    pb.redirectOutput(logFile.toFile());
    return pb.start();
  }

  private void awaitReadyFile(Path readyFile, Process process, Path logFile) throws Exception {
    awaitCondition(() -> Files.exists(readyFile), process, logFile);
  }

  private void awaitCondition(BooleanSupplier condition, Process process, Path logFile) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      if (!process.isAlive()) {
        throw new AssertionError("Worker process exited prematurely with code " + process.exitValue()
            + "\n--- worker log ---\n" + readLogSafe(logFile));
      }
      Thread.sleep(100);
    }
    throw new AssertionError("Timed out waiting for condition\n--- worker log ---\n" + readLogSafe(logFile));
  }

  private long awaitPendingStable(String streamKey, String groupName, long expectedPending) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    long pending = -1;
    while (System.nanoTime() < deadline) {
      pending = redisService.streamPendingCount(streamKey, groupName);
      if (pending == expectedPending) {
        return pending;
      }
      Thread.sleep(100);
    }
    assertThat(pending).isEqualTo(expectedPending);
    return pending;
  }

  private void killForciblyAndWait(Process process) throws InterruptedException {
    process.destroyForcibly();
    boolean exited = process.waitFor(10, TimeUnit.SECONDS);
    assertThat(exited).isTrue();
    assertThat(process.isAlive()).isFalse();
  }

  private void destroyQuietly(Process process) {
    if (process == null) {
      return;
    }
    if (process.isAlive()) {
      process.destroy();
      try {
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
          process.destroyForcibly();
          process.waitFor(5, TimeUnit.SECONDS);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        process.destroyForcibly();
      }
    }
  }

  private String readLogSafe(Path logFile) {
    try {
      return Files.exists(logFile) ? Files.readString(logFile, StandardCharsets.UTF_8) : "<no log>";
    } catch (IOException e) {
      return "<failed to read log: " + e.getMessage() + ">";
    }
  }

  private static PaperPageEntity page(
      Long paperId, int pageNo, PageSource source, PageStatus status, String imageKey) {
    PaperPageEntity page = new PaperPageEntity();
    page.setPaperId(paperId);
    page.setPageNo(pageNo);
    page.setSource(source);
    page.setStatus(status);
    page.setImageKey(imageKey);
    page.setUpdatedAt(LocalDateTime.now());
    return page;
  }

  private static byte[] sampleJpegBytes() throws IOException {
    BufferedImage image = new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = image.createGraphics();
    try {
      g.setColor(Color.WHITE);
      g.fillRect(0, 0, 200, 200);
      g.setColor(Color.BLACK);
      g.drawRect(30, 60, 100, 80);
    } finally {
      g.dispose();
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ImageIO.write(image, "jpg", out);
    return out.toByteArray();
  }

  private static InterviewQuestionDTO sampleQuestion(int index) {
    return new InterviewQuestionDTO(
        index,
        "1. 下列关于事务隔离级别的说法正确的是？",
        "SINGLE_CHOICE",
        "数据库",
        "事务",
        null,
        null,
        null,
        false,
        null,
        "A",
        List.of("隔离级别"),
        "选对得 5 分",
        null,
        5,
        InterviewQuestionDTO.TYPE_SINGLE_CHOICE,
        List.of(
            new InterviewQuestionDTO.QuestionOption("A", "可重复读"),
            new InterviewQuestionDTO.QuestionOption("B", "读未提交")),
        "A 选项正确。",
        null,
        null,
        null,
        null,
        null,
        false);
  }

  private static String id() {
    return UUID.randomUUID().toString();
  }

  @Configuration
  @EnableAutoConfiguration
  @EnableTransactionManagement(proxyTargetClass = true)
  @EntityScan(basePackages = {
      "interview.guide.modules.practice.model",
      "interview.guide.modules.resume.model",
      "interview.guide.modules.knowledgebase.model",
      "interview.guide.modules.voiceinterview.model",
      "interview.guide.modules.quiz.model"
  })
  @EnableJpaRepositories(basePackages = {
      "interview.guide.modules.practice.repository",
      "interview.guide.modules.resume.repository",
      "interview.guide.modules.knowledgebase.repository",
      "interview.guide.modules.voiceinterview.repository",
      "interview.guide.modules.quiz.repository"
  })
  static class ControlPlaneConfig {

    @Bean
    ObjectMapper objectMapper() {
      return new ObjectMapper();
    }

    @Bean(destroyMethod = "shutdown")
    RedissonClient redissonClient() {
      Config config = new Config();
      config.useSingleServer()
          .setAddress("redis://" + System.getenv("REDIS_HOST") + ":" + System.getenv("REDIS_PORT"))
          .setDatabase(Integer.parseInt(System.getenv("REDIS_DATABASE")))
          .setConnectionMinimumIdleSize(1)
          .setConnectionPoolSize(8);
      return Redisson.create(config);
    }

    @Bean
    RedisService redisService(RedissonClient redissonClient) {
      return new RedisService(redissonClient);
    }

    @Bean
    TransactionalExecutor transactionalExecutor() {
      return new TransactionalExecutor();
    }

    @Bean
    OwnerScope ownerScope() {
      return new OwnerScope();
    }

    @Bean
    StorageConfigProperties storageConfigProperties() {
      StorageConfigProperties props = new StorageConfigProperties();
      props.setEndpoint(System.getenv("APP_STORAGE_ENDPOINT"));
      props.setAccessKey(System.getenv("APP_STORAGE_ACCESS_KEY"));
      props.setSecretKey(System.getenv("APP_STORAGE_SECRET_KEY"));
      props.setBucket(System.getenv("APP_STORAGE_BUCKET"));
      props.setAutoCreateBucket(false);
      return props;
    }

    @Bean(destroyMethod = "close")
    S3Client s3Client(StorageConfigProperties storageConfig) {
      return S3Client.builder()
          .endpointOverride(URI.create(storageConfig.getEndpoint()))
          .region(Region.of(storageConfig.getRegion()))
          .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
              storageConfig.getAccessKey(), storageConfig.getSecretKey())))
          .forcePathStyle(true)
          .build();
    }

    @Bean
    FileStorageService fileStorageService(S3Client s3Client, StorageConfigProperties storageConfig) {
      return new FileStorageService(s3Client, storageConfig);
    }

    @Bean
    InterviewSessionCache interviewSessionCache(RedisService redisService, ObjectMapper objectMapper) {
      return new InterviewSessionCache(redisService, objectMapper);
    }

    @Bean
    PaperInputStreamProducer paperInputStreamProducer(RedisService redisService, ResumeRepository papers) {
      return new PaperInputStreamProducer(redisService, papers);
    }

    @Bean
    PaperInputRecoveryScheduler paperInputRecoveryScheduler(
        ResumeRepository papers, PaperInputStreamProducer producer) {
      PaperInputRecoveryProperties props = new PaperInputRecoveryProperties();
      props.setPendingThreshold(Duration.ofMinutes(10));
      props.setProcessingThreshold(Duration.ofMinutes(15));
      return new PaperInputRecoveryScheduler(papers, producer, props);
    }

    @Bean
    PaperRecognitionStreamProducer paperRecognitionStreamProducer(
        RedisService redisService, ResumeRepository papers) {
      return new PaperRecognitionStreamProducer(redisService, papers);
    }

    @Bean
    PaperContentGuard paperContentGuard(RedisService redisService, InterviewSessionRepository sessions) {
      return new PaperContentGuard(redisService, sessions);
    }

    @Bean
    PaperRecognitionPagePublishService paperRecognitionPagePublishService(
        ResumeRepository papers,
        PaperPageRepository pages,
        PaperAssetRepository assets,
        JdbcTemplate jdbc,
        PaperContentGuard contentGuard,
        ObjectMapper objectMapper) {
      return new PaperRecognitionPagePublishService(papers, pages, assets, jdbc, contentGuard, objectMapper);
    }

    @Bean
    PaperRecognitionRecoveryScheduler paperRecognitionRecoveryScheduler(
        ResumeRepository papers,
        PaperRecognitionStreamProducer producer,
        PaperRecognitionPagePublishService pagePublisher) {
      PaperRecognitionRecoveryProperties props = new PaperRecognitionRecoveryProperties();
      props.setPendingThreshold(Duration.ofMinutes(10));
      props.setProcessingThreshold(Duration.ofMinutes(15));
      return new PaperRecognitionRecoveryScheduler(papers, producer, props, null, pagePublisher);
    }

    @Bean
    PaperExtractionStreamProducer paperExtractionStreamProducer(
        RedisService redisService, ResumeRepository papers, TransactionalExecutor transactions) {
      return new PaperExtractionStreamProducer(redisService, papers, transactions);
    }

    @Bean
    PaperExtractionRecoveryScheduler paperExtractionRecoveryScheduler(
        ResumeRepository papers, PaperExtractionStreamProducer producer) {
      ResumeAnalysisRecoveryProperties props = new ResumeAnalysisRecoveryProperties();
      props.setPendingThreshold(Duration.ofMinutes(10));
      props.setProcessingThreshold(Duration.ofMinutes(15));
      return new PaperExtractionRecoveryScheduler(papers, producer, props);
    }

    @Bean
    InterviewQuestionGenStreamProducer interviewQuestionGenStreamProducer(
        RedisService redisService, InterviewSessionRepository sessions) {
      return new InterviewQuestionGenStreamProducer(redisService, sessions);
    }

    @Bean
    QuestionGenRecoveryScheduler questionGenRecoveryScheduler(
        InterviewSessionRepository sessions, InterviewQuestionGenStreamProducer producer) {
      QuestionGenRecoveryProperties props = new QuestionGenRecoveryProperties();
      props.setPendingThreshold(Duration.ofMinutes(10));
      props.setProcessingThreshold(Duration.ofMinutes(15));
      return new QuestionGenRecoveryScheduler(sessions, producer, props);
    }

    @Bean
    EvaluateStreamProducer evaluateStreamProducer(
        RedisService redisService, InterviewSessionRepository sessions, TransactionalExecutor transactions) {
      return new EvaluateStreamProducer(redisService, sessions, transactions);
    }

    @Bean
    EvaluateOutboxScheduler evaluateOutboxScheduler(
        JdbcTemplate jdbc, EvaluateStreamProducer producer) {
      return new EvaluateOutboxScheduler(jdbc, producer, new InterviewEvaluationRecoveryProperties());
    }

    @Bean
    EvaluateRecoveryScheduler evaluateRecoveryScheduler(
        InterviewSessionRepository sessions, EvaluateStreamProducer producer) {
      InterviewEvaluationRecoveryProperties props = new InterviewEvaluationRecoveryProperties();
      props.setProcessingThreshold(Duration.ofMinutes(15));
      return new EvaluateRecoveryScheduler(sessions, producer, props);
    }

    @Bean
    VoiceEvaluateStreamProducer voiceEvaluateStreamProducer(
        RedisService redisService, TransactionalExecutor transactions) {
      return new VoiceEvaluateStreamProducer(redisService, null, transactions);
    }

    @Bean
    VoiceInterviewService voiceInterviewService(
        VoiceInterviewSessionRepository sessions,
        VoiceInterviewMessageRepository messages,
        VoiceInterviewEvaluationRepository evaluations,
        RedissonClient redissonClient,
        VoiceEvaluateStreamProducer producer) {
      return new VoiceInterviewService(
          sessions, messages, evaluations, redissonClient, new VoiceInterviewProperties(),
          producer, mock(LlmProviderRegistry.class));
    }

    @Bean
    QuestionGenerationStateService questionGenerationStateService(
        OwnerScope ownerScope,
        KnowledgeBaseRepository knowledgeBases,
        KnowledgeBaseQuestionRepository questions,
        ObjectMapper objectMapper) {
      return new QuestionGenerationStateService(ownerScope, knowledgeBases, questions, objectMapper);
    }

    @Bean
    QuestionGenStreamProducer questionGenStreamProducer(
        RedisService redisService, QuestionGenerationStateService stateService) {
      return new QuestionGenStreamProducer(redisService, stateService);
    }

    @Bean
    QuestionGenerationRecoveryScheduler questionGenerationRecoveryScheduler(
        KnowledgeBaseRepository knowledgeBases,
        QuestionGenerationStateService stateService,
        QuestionGenStreamProducer producer) {
      return new QuestionGenerationRecoveryScheduler(knowledgeBases, stateService, producer);
    }

    @Bean
    VectorizeStreamProducer vectorizeStreamProducer(
        RedisService redisService, KnowledgeBaseRepository knowledgeBases) {
      return new VectorizeStreamProducer(redisService, knowledgeBases);
    }

    @Bean
    VectorizeRecoveryScheduler vectorizeRecoveryScheduler(
        KnowledgeBaseRepository knowledgeBases, VectorizeStreamProducer producer) {
      VectorizeRecoveryProperties props = new VectorizeRecoveryProperties();
      props.setPendingThreshold(Duration.ofMinutes(10));
      props.setProcessingThreshold(Duration.ofMinutes(15));
      return new VectorizeRecoveryScheduler(knowledgeBases, producer, props);
    }
  }
}
