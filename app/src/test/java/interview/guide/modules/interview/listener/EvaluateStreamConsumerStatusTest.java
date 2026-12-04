package interview.guide.modules.interview.listener;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.async.StreamWorkerRegistry;
import interview.guide.infrastructure.redis.RedisService;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import interview.guide.modules.interview.service.AnswerEvaluationService;
import interview.guide.modules.practice.service.InterviewPersistenceService;
import interview.guide.modules.interview.service.InterviewEvaluationFinishService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("评估消费者条件领取")
class EvaluateStreamConsumerStatusTest {

  @Mock
  private RedisService redisService;
  @Mock
  private StreamWorkerRegistry workerRegistry;
  @Mock
  private InterviewSessionRepository sessionRepository;
  @Mock
  private AnswerEvaluationService evaluationService;
  @Mock
  private InterviewPersistenceService persistenceService;
  @Mock
  private ObjectMapper objectMapper;
  @Mock
  private LlmProviderRegistry llmProviderRegistry;
  @Mock
  private InterviewEvaluationFinishService finishService;

  private EvaluateStreamConsumer consumer;

  @BeforeEach
  void setUp() {
    consumer = new EvaluateStreamConsumer(
        redisService,
        workerRegistry,
        sessionRepository,
        evaluationService,
        persistenceService,
        objectMapper,
        llmProviderRegistry,
        finishService
    );
  }

  @Test
  @DisplayName("只有 PENDING 转 PROCESSING 成功才执行批改")
  void claimsOnlyPendingTask() {
    when(sessionRepository.claimEvaluateTask(
        eq("session-1"), eq("task"), anyString(), any(LocalDateTime.class), anyInt())).thenReturn(1);
    when(sessionRepository.claimEvaluateTask(
        eq("session-2"), eq("task"), anyString(), any(LocalDateTime.class), anyInt())).thenReturn(0);

    assertThat(consumer.tryMarkProcessing(new EvaluateStreamConsumer.EvaluatePayload("session-1", "task", "attempt")))
        .isTrue();
    assertThat(consumer.tryMarkProcessing(new EvaluateStreamConsumer.EvaluatePayload("session-2", "task", "attempt")))
        .isFalse();
    verify(sessionRepository).failExhaustedEvaluateTask(eq("session-2"), eq("task"), anyInt(), anyString());
  }

  @Test
  @DisplayName("完成、失败和重试都使用条件状态更新")
  void usesConditionalTerminalUpdates() {
    EvaluateStreamConsumer.EvaluatePayload payload =
        new EvaluateStreamConsumer.EvaluatePayload("session-1", "task", "attempt");

    consumer.markCompleted(payload);
    consumer.markFailed(payload, "失败");
    consumer.retryMessage(payload, 1);

    verify(sessionRepository).failEvaluateIfProcessing("session-1", payload.attemptId(), "失败");
    verify(sessionRepository).resetEvaluateToPending("session-1", payload.attemptId());
  }
}
