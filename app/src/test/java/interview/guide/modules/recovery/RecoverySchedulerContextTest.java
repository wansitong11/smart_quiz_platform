package interview.guide.modules.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openai.core.http.Headers;
import com.openai.errors.InternalServerException;
import com.openai.errors.NotFoundException;
import com.openai.errors.PermissionDeniedException;
import com.openai.errors.RateLimitException;
import com.openai.errors.UnauthorizedException;
import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.common.ai.AiErrorMessages;
import interview.guide.common.ai.AiFeature;
import interview.guide.common.ai.RetryableFailureClassifier;
import interview.guide.common.async.recovery.PaperInputRecoveryProperties;
import interview.guide.common.async.recovery.PaperRecognitionRecoveryProperties;
import interview.guide.common.async.recovery.QuestionGenRecoveryProperties;
import interview.guide.common.async.recovery.VectorizeRecoveryProperties;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.interview.listener.InterviewQuestionGenStreamProducer;
import interview.guide.modules.interview.listener.QuestionGenRecoveryScheduler;
import interview.guide.modules.knowledgebase.listener.QuestionGenStreamProducer;
import interview.guide.modules.knowledgebase.listener.QuestionGenerationRecoveryScheduler;
import interview.guide.modules.knowledgebase.listener.VectorizeRecoveryScheduler;
import interview.guide.modules.knowledgebase.listener.VectorizeStreamProducer;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.QuestionGenStatus;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.service.QuestionGenerationStateService;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import interview.guide.modules.resume.listener.PaperInputRecoveryScheduler;
import interview.guide.modules.resume.listener.PaperInputStreamProducer;
import interview.guide.modules.resume.listener.PaperOriginalUploadRecoveryScheduler;
import interview.guide.modules.resume.listener.PaperRecognitionRecoveryScheduler;
import interview.guide.modules.resume.listener.PaperRecognitionStreamProducer;
import interview.guide.modules.resume.repository.ResumeRepository;
import interview.guide.modules.resume.service.PaperOriginalUploadService;
import interview.guide.modules.resume.service.PaperPageRecognitionProcessor;
import interview.guide.modules.resume.service.PaperRecognitionPagePublishService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

@DisplayName("恢复调度器 ownerId 透传与 AI 配置类失败判定")
class RecoverySchedulerContextTest {

  private final List<AiCallContextHolder.AiCallContext> seen = new ArrayList<>();

  @AfterEach
  void tearDown() {
    AiCallContextHolder.clear();
  }

  private boolean record() {
    seen.add(AiCallContextHolder.get());
    return true;
  }

  private void assertSeen(Long ownerId, AiFeature feature, int times) {
    assertThat(seen).hasSize(times);
    for (AiCallContextHolder.AiCallContext context : seen) {
      assertThat(context.userId()).isEqualTo(ownerId);
      assertThat(context.feature()).isEqualTo(feature);
      assertThat(context.source()).isEqualTo("RECOVERY");
    }
    assertThat(AiCallContextHolder.get()).as("调用后不得泄漏 ThreadLocal").isNull();
  }

  @Test
  @DisplayName("试卷识别恢复：以 recognitionTaskOwnerId 补投")
  void paperRecognition() {
    ResumeRepository repo = mock(ResumeRepository.class);
    PaperRecognitionStreamProducer producer = mock(PaperRecognitionStreamProducer.class);
    PaperRecognitionPagePublishService publisher = mock(PaperRecognitionPagePublishService.class);
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setId(1L);
    paper.setOwnerId(7L);
    paper.setRecognitionTaskOwnerId(7L);
    paper.setRecognitionTaskId("t1");
    when(repo.findStaleByRecognitionStatus(eq(RecognitionStatus.PENDING), any(LocalDateTime.class),
        any(Pageable.class))).thenReturn(List.of(paper));
    when(publisher.prepareRecovery(any(), any(), any(), any(), anyBoolean(), anyInt()))
        .thenReturn(true);
    doAnswer(inv -> record()).when(producer).sendRecognitionTask(any(), anyString());

    new PaperRecognitionRecoveryScheduler(repo, producer, new PaperRecognitionRecoveryProperties(),
        mock(PaperPageRecognitionProcessor.class), publisher).recoverStuckTasks();

    assertSeen(7L, AiFeature.PAPER_RECOGNIZE, 1);
  }

  @Test
  @DisplayName("试卷输入恢复：以 paper.ownerId 补投")
  void paperInput() {
    ResumeRepository repo = mock(ResumeRepository.class);
    PaperInputStreamProducer producer = mock(PaperInputStreamProducer.class);
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setId(2L);
    paper.setOwnerId(8L);
    paper.setInputTaskId("t2");
    when(repo.findStaleByInputStatus(eq(AsyncTaskStatus.PENDING), any(LocalDateTime.class),
        any(Pageable.class))).thenReturn(List.of(paper));
    when(repo.touchQueuedInputForRecovery(eq(2L), eq("t2"), any(), any())).thenReturn(1);
    when(repo.findById(2L)).thenReturn(Optional.of(paper));
    when(repo.incrementInputRecoveryCount(2L, "t2")).thenReturn(1);
    doAnswer(inv -> record()).when(producer).sendInputTask(2L, "t2");

    new PaperInputRecoveryScheduler(repo, producer, new PaperInputRecoveryProperties())
        .recoverStuckTasks();

    assertSeen(8L, AiFeature.PAPER_IMPORT, 1);
  }

  @Test
  @DisplayName("试卷原文件上传恢复：以 paper.ownerId 补投")
  void paperOriginalUpload() {
    ResumeRepository repo = mock(ResumeRepository.class);
    PaperOriginalUploadService uploads = mock(PaperOriginalUploadService.class);
    PaperInputStreamProducer producer = mock(PaperInputStreamProducer.class);
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setId(3L);
    paper.setOwnerId(9L);
    paper.setInputTaskId("t3");
    when(repo.findStaleOriginalUploads(any(LocalDateTime.class), any(Pageable.class)))
        .thenReturn(List.of(paper));
    when(uploads.recoverUploaded(any(), any(), any())).thenReturn(true);
    doAnswer(inv -> record()).when(producer).sendInputTask(3L, "t3");

    new PaperOriginalUploadRecoveryScheduler(repo, uploads, producer,
        new PaperInputRecoveryProperties()).recover();

    assertSeen(9L, AiFeature.PAPER_IMPORT, 1);
  }

  @Test
  @DisplayName("面试出题恢复：以 session.ownerId 补投")
  void interviewQuestionGen() {
    InterviewSessionRepository repo = mock(InterviewSessionRepository.class);
    InterviewQuestionGenStreamProducer producer = mock(InterviewQuestionGenStreamProducer.class);
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setOwnerId(10L);
    session.setSessionId("s1");
    when(repo.findStaleByQuestionStatus(eq(AsyncTaskStatus.PENDING), any(LocalDateTime.class),
        any(Pageable.class))).thenReturn(List.of(session));
    when(repo.touchQueuedQuestionGenForRecovery(eq("s1"), any(), any())).thenReturn(1);
    when(repo.findBySessionId("s1")).thenReturn(Optional.of(session));
    doAnswer(inv -> record()).when(producer).sendQuestionGenTask("s1");

    new QuestionGenRecoveryScheduler(repo, producer, new QuestionGenRecoveryProperties())
        .recoverStuckTasks();

    assertSeen(10L, AiFeature.INTERVIEW_QUESTION_GEN, 1);
  }

  @Test
  @DisplayName("知识库题目生成恢复：排队与处理中两处补投均带 ownerId")
  void knowledgeBaseQuestionGeneration() {
    KnowledgeBaseRepository repo = mock(KnowledgeBaseRepository.class);
    QuestionGenerationStateService state = mock(QuestionGenerationStateService.class);
    QuestionGenStreamProducer producer = mock(QuestionGenStreamProducer.class);
    KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
    kb.setId(4L);
    kb.setOwnerId(11L);
    kb.setQuestionGenTaskId("t4");
    when(repo.findStaleQuestionGenerationTasks(eq(QuestionGenStatus.QUEUED), any()))
        .thenReturn(List.of(kb));
    when(repo.findStaleQuestionGenerationTasks(eq(QuestionGenStatus.PROCESSING), any()))
        .thenReturn(List.of(kb));
    when(state.touchQueuedForRecovery(eq(4L), eq("t4"), any())).thenReturn(true);
    when(state.resetStaleProcessing(eq(4L), eq("t4"), any())).thenReturn(true);
    doAnswer(inv -> record()).when(producer).sendGenerateTask(4L, "t4");

    new QuestionGenerationRecoveryScheduler(repo, state, producer).recoverStaleTasks();

    assertSeen(11L, AiFeature.KB_QUESTION_GEN, 2);
  }

  @Test
  @DisplayName("知识库向量化恢复：以 kb.ownerId 补投")
  void knowledgeBaseVectorize() {
    KnowledgeBaseRepository repo = mock(KnowledgeBaseRepository.class);
    VectorizeStreamProducer producer = mock(VectorizeStreamProducer.class);
    KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
    kb.setId(5L);
    kb.setOwnerId(12L);
    when(repo.findStaleByVectorStatus(eq(VectorStatus.PENDING), any(LocalDateTime.class),
        any(Pageable.class))).thenReturn(List.of(kb));
    when(repo.touchQueuedVectorForRecovery(eq(5L), any(), any())).thenReturn(1);
    when(repo.findById(5L)).thenReturn(Optional.of(kb));
    doAnswer(inv -> record()).when(producer).sendVectorizeTask(5L);

    new VectorizeRecoveryScheduler(repo, producer, new VectorizeRecoveryProperties())
        .recoverStuckTasks();

    assertSeen(12L, AiFeature.KB_VECTORIZE, 1);
  }

  @Test
  @DisplayName("配置类失败（401/403/404、欠费、模型不存在）不可重试；429、5xx、超时、普通异常不受影响")
  void classifiesAiConfigFailures() {
    Headers headers = Headers.builder().build();
    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(
        UnauthorizedException.builder().headers(headers).build())).isTrue();
    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(
        PermissionDeniedException.builder().headers(headers).build())).isTrue();
    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(
        NotFoundException.builder().headers(headers).build())).isTrue();
    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(
        new RuntimeException("wrap", new IllegalStateException("Invalid API Key provided")))).isTrue();
    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(
        new RuntimeException("Insufficient balance"))).isTrue();
    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(
        new RuntimeException("The model not found"))).isTrue();

    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(
        RateLimitException.builder().headers(headers).build())).isFalse();
    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(
        InternalServerException.builder().statusCode(500).headers(headers).build())).isFalse();
    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(
        new RuntimeException("read timed out"))).isFalse();
    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(
        new RuntimeException("boom"))).isFalse();
    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(
        new BusinessException(ErrorCode.AI_RATE_LIMIT_EXCEEDED, "限流"))).isFalse();
    assertThat(RetryableFailureClassifier.isNonRetryableAiConfigFailure(null)).isFalse();
  }

  @Test
  @DisplayName("错误文案不再硬编码百炼与环境变量名")
  void errorMessagesAreVendorNeutral() {
    for (String raw : new String[] {"Free quota exhausted", "Invalid API Key", "model not found"}) {
      String text = AiErrorMessages.describe(new RuntimeException(raw)).orElseThrow();
      assertThat(text).doesNotContain("百炼", "AI_BAILIAN_API_KEY", "AI_MODEL");
      assertThat(text).contains("我的模型");
    }
    assertThat(AiErrorMessages.describe(new RuntimeException("Insufficient balance")).orElseThrow())
        .doesNotContain("百炼控制台");
    assertThat(ErrorCode.AI_BYOK_REQUIRED.getCode()).isEqualTo(7008);
  }
}
