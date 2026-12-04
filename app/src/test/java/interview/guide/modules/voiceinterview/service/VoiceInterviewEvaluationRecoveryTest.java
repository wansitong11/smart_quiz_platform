package interview.guide.modules.voiceinterview.service;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.listener.VoiceEvaluateStreamProducer;
import interview.guide.modules.voiceinterview.model.OralPracticeSessionEntity;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionStatus;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewEvaluationRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewMessageRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewSessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("语音评估任务恢复")
class VoiceInterviewEvaluationRecoveryTest {

    @Mock
    private VoiceInterviewSessionRepository sessionRepository;

    @Mock
    private VoiceInterviewMessageRepository messageRepository;

    @Mock
    private VoiceInterviewEvaluationRepository evaluationRepository;

    @Mock
    private RedissonClient redissonClient;

    @Mock
    private VoiceInterviewProperties properties;

    @Mock
    private VoiceEvaluateStreamProducer voiceEvaluateStreamProducer;

    @Mock
    private LlmProviderRegistry llmProviderRegistry;

    @Mock
    private RBucket<OralPracticeSessionEntity> sessionBucket;

    private VoiceInterviewService voiceInterviewService;

    @BeforeEach
    void setUp() {
        voiceInterviewService = new VoiceInterviewService(
            sessionRepository,
            messageRepository,
            evaluationRepository,
            redissonClient,
            properties,
            voiceEvaluateStreamProducer,
            llmProviderRegistry
        );
        lenient().when(redissonClient.<OralPracticeSessionEntity>getBucket(anyString()))
            .thenReturn(sessionBucket);
    }

    @Test
    @DisplayName("WebSocket 异常断开结束会话后也应投递评估任务")
    void shouldEnqueueEvaluationAfterDisconnectEndsSession() {
        OralPracticeSessionEntity session = inProgressSession(1L);
        when(sessionRepository.findById(1L)).thenReturn(Optional.of(session));

        voiceInterviewService.endSessionIfInProgress("1");

        assertThat(session.getStatus()).isEqualTo(VoiceInterviewSessionStatus.COMPLETED);
        assertThat(session.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.PENDING);
        verify(voiceEvaluateStreamProducer).sendEvaluateTask("1");
    }

    @Test
    @DisplayName("定时结束超时会话后应投递评估任务")
    void shouldEnqueueEvaluationAfterCleaningStaleInterview() {
        OralPracticeSessionEntity session = inProgressSession(2L);
        when(sessionRepository.findByStatusAndStartTimeBefore(
            eq(VoiceInterviewSessionStatus.IN_PROGRESS),
            any(LocalDateTime.class)
        )).thenReturn(List.of(session));
        stubNoStaleEvaluations();

        int cleaned = voiceInterviewService.cleanupStaleSessions();

        assertThat(cleaned).isEqualTo(1);
        verify(voiceEvaluateStreamProducer).sendEvaluateTask("2");
    }

    @Test
    @DisplayName("长时间停留在 PENDING 的评估应自动重新投递")
    void shouldRequeueStalePendingEvaluation() {
        OralPracticeSessionEntity session = OralPracticeSessionEntity.builder()
            .id(3L)
            .status(VoiceInterviewSessionStatus.COMPLETED)
            .evaluateStatus(AsyncTaskStatus.PENDING)
            .updatedAt(LocalDateTime.now().minusMinutes(10))
            .build();
        when(sessionRepository.findByStatusAndStartTimeBefore(
            eq(VoiceInterviewSessionStatus.IN_PROGRESS),
            any(LocalDateTime.class)
        )).thenReturn(List.of());
        when(sessionRepository.findByEvaluateStatusAndUpdatedAtBefore(
            eq(AsyncTaskStatus.PENDING),
            any(LocalDateTime.class)
        )).thenReturn(List.of(session));
        when(sessionRepository.findByEvaluateStatusAndUpdatedAtBefore(
            eq(AsyncTaskStatus.PROCESSING),
            any(LocalDateTime.class)
        )).thenReturn(List.of());
        when(sessionRepository.touchStalePendingEvaluation(eq(3L),
            any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(1);

        int cleaned = voiceInterviewService.cleanupStaleSessions();

        assertThat(cleaned).isEqualTo(1);
        verify(voiceEvaluateStreamProducer).sendEvaluateTask("3");
    }

    @Test
    @DisplayName("评估状态更新后应清除会话缓存")
    void shouldInvalidateSessionCacheAfterEvaluationStatusChanges() {
        OralPracticeSessionEntity session = OralPracticeSessionEntity.builder()
            .id(4L)
            .evaluateStatus(AsyncTaskStatus.PENDING)
            .build();
        when(sessionRepository.findById(4L)).thenReturn(Optional.of(session));

        voiceInterviewService.updateEvaluateStatus(4L, AsyncTaskStatus.COMPLETED, null);

        assertThat(session.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.COMPLETED);
        verify(sessionBucket).delete();
    }

    @Test
    @DisplayName("条件状态更新成功时应按每次状态迁移清理会话缓存")
    void shouldInvalidateSessionCacheForEachSuccessfulConditionalTransition() {
        when(sessionRepository.tryMarkEvaluateProcessing(eq(5L), any(LocalDateTime.class)))
            .thenReturn(1);
        when(sessionRepository.completeEvaluateIfProcessing(eq(5L), any(LocalDateTime.class)))
            .thenReturn(1);
        when(sessionRepository.failEvaluateIfProcessing(
            eq(5L), anyString(), any(LocalDateTime.class))).thenReturn(1);
        when(sessionRepository.resetEvaluateToPending(eq(5L), any(LocalDateTime.class)))
            .thenReturn(1);
        when(sessionRepository.failEvaluateIfPending(
            eq(5L), anyString(), any(LocalDateTime.class))).thenReturn(1);

        assertThat(voiceInterviewService.tryMarkEvaluateProcessing(5L)).isTrue();
        assertThat(voiceInterviewService.completeEvaluateIfProcessing(5L)).isTrue();
        assertThat(voiceInterviewService.failEvaluateIfProcessing(5L, "失败")).isTrue();
        assertThat(voiceInterviewService.resetEvaluateToPending(5L)).isTrue();
        assertThat(voiceInterviewService.failEvaluateIfPending(5L, "重投失败")).isTrue();

        verify(sessionBucket, times(5)).delete();
    }

    @Test
    @DisplayName("条件状态未命中时不应误清理会话缓存")
    void shouldNotInvalidateSessionCacheWhenConditionalTransitionMisses() {
        when(sessionRepository.tryMarkEvaluateProcessing(eq(6L), any(LocalDateTime.class)))
            .thenReturn(0);
        when(sessionRepository.completeEvaluateIfProcessing(eq(6L), any(LocalDateTime.class)))
            .thenReturn(0);
        when(sessionRepository.failEvaluateIfProcessing(
            eq(6L), anyString(), any(LocalDateTime.class))).thenReturn(0);
        when(sessionRepository.resetEvaluateToPending(eq(6L), any(LocalDateTime.class)))
            .thenReturn(0);
        when(sessionRepository.failEvaluateIfPending(
            eq(6L), anyString(), any(LocalDateTime.class))).thenReturn(0);

        assertThat(voiceInterviewService.tryMarkEvaluateProcessing(6L)).isFalse();
        assertThat(voiceInterviewService.completeEvaluateIfProcessing(6L)).isFalse();
        assertThat(voiceInterviewService.failEvaluateIfProcessing(6L, "失败")).isFalse();
        assertThat(voiceInterviewService.resetEvaluateToPending(6L)).isFalse();
        assertThat(voiceInterviewService.failEvaluateIfPending(6L, "重投失败")).isFalse();

        verify(sessionBucket, never()).delete();
    }

    @Test
    @DisplayName("PENDING 评估应在三分钟后进入自动恢复范围")
    void shouldUseThreeMinutePendingRecoveryThreshold() {
        when(sessionRepository.findByStatusAndStartTimeBefore(
            eq(VoiceInterviewSessionStatus.IN_PROGRESS),
            any(LocalDateTime.class)
        )).thenReturn(List.of());
        stubNoStaleEvaluations();
        ArgumentCaptor<LocalDateTime> thresholdCaptor =
            ArgumentCaptor.forClass(LocalDateTime.class);

        voiceInterviewService.cleanupStaleSessions();

        verify(sessionRepository).findByEvaluateStatusAndUpdatedAtBefore(
            eq(AsyncTaskStatus.PENDING),
            thresholdCaptor.capture()
        );
        long thresholdAgeMinutes = Duration.between(
            thresholdCaptor.getValue(),
            LocalDateTime.now()
        ).toMinutes();
        assertThat(thresholdAgeMinutes).isEqualTo(3);
    }

    private OralPracticeSessionEntity inProgressSession(Long sessionId) {
        return OralPracticeSessionEntity.builder()
            .id(sessionId)
            .status(VoiceInterviewSessionStatus.IN_PROGRESS)
            .startTime(LocalDateTime.now().minusMinutes(5))
            .build();
    }

    private void stubNoStaleEvaluations() {
        when(sessionRepository.findByEvaluateStatusAndUpdatedAtBefore(
            eq(AsyncTaskStatus.PENDING),
            any(LocalDateTime.class)
        )).thenReturn(List.of());
        when(sessionRepository.findByEvaluateStatusAndUpdatedAtBefore(
            eq(AsyncTaskStatus.PROCESSING),
            any(LocalDateTime.class)
        )).thenReturn(List.of());
    }
}
