package interview.guide.modules.interview.service;

import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.modules.practice.service.EvaluationSubmissionService;
import interview.guide.modules.practice.service.PaperDraftService;

import interview.guide.modules.practice.service.InterviewSessionService;

import interview.guide.modules.practice.service.InterviewPersistenceService;

import interview.guide.common.ai.AiCostControl;
import interview.guide.infrastructure.redis.InterviewSessionCache;
import interview.guide.infrastructure.redis.InterviewSessionCache.CachedSession;
import interview.guide.infrastructure.redis.RedisService;
import interview.guide.modules.interview.listener.EvaluateStreamProducer;
import interview.guide.modules.interview.listener.InterviewQuestionGenStreamProducer;
import interview.guide.modules.practice.model.CreateInterviewRequest;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.InterviewSessionDTO;
import interview.guide.modules.practice.model.InterviewSessionDTO.SessionStatus;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("文本面试创建幂等性")
class InterviewSessionIdempotencyTest {

  @Mock
  private InterviewQuestionService questionService;
  @Mock
  private InterviewPersistenceService persistenceService;
  @Mock
  private InterviewSessionCache sessionCache;
  @Mock
  private EvaluateStreamProducer evaluateStreamProducer;
  @Mock
  private InterviewQuestionGenStreamProducer questionGenStreamProducer;
  @Mock
  private RedisService redisService;
  @Mock
  private AiCostControl aiCostControl;

  private ObjectMapper objectMapper;
  private InterviewSessionService service;

  @BeforeEach
  void setUp() {
    objectMapper = new ObjectMapper();
    service = new InterviewSessionService(
        persistenceService,
        sessionCache,
        objectMapper,
        evaluateStreamProducer,
        questionGenStreamProducer,
        redisService,
        aiCostControl,
        new TransactionalExecutor(),
        org.mockito.Mockito.mock(EvaluationSubmissionService.class),
        org.mockito.Mockito.mock(PaperDraftService.class)
    );
    when(redisService.executeWithLock(anyString(), anyLong(), anyLong(), any(), any()))
        .thenAnswer(invocation -> {
          RedisService.LockedOperation<?> operation = invocation.getArgument(4);
          return operation.execute();
        });
  }

  @Test
  @DisplayName("Redis 结果映射丢失后应从数据库恢复同一会话，不再次调用 LLM")
  void restoresExistingSessionFromDatabaseWhenRedisMappingIsMissing() {
    String requestId = "request-20260803";
    String existingSessionId = "existing-session";
    InterviewQuestionDTO question = InterviewQuestionDTO.create(0, "什么是 JVM？", "JVM", "JVM");
    PracticeSessionEntity entity = new PracticeSessionEntity();
    entity.setSessionId(existingSessionId);
    entity.setRequestId(requestId);
    when(redisService.get("interview:create:result:" + requestId)).thenReturn(null);
    when(persistenceService.findByRequestId(requestId)).thenReturn(Optional.of(entity));
    CachedSession cached = new CachedSession(
        existingSessionId,
        "",
        null,
        null,
        null,
        PaperTree.fromFlatQuestions(List.of(question), "幂等测试"),
        0,
        SessionStatus.CREATED,
        objectMapper
    );
    when(sessionCache.getSession(existingSessionId)).thenReturn(Optional.of(cached));
    CreateInterviewRequest request = new CreateInterviewRequest(
        "",
        8,
        null,
        true,
        "glm",
        "chinese",
        "mid",
        null,
        null,
        requestId
    );

    InterviewSessionDTO result = service.createSession(request);

    assertThat(result.sessionId()).isEqualTo(existingSessionId);
    verify(questionService, never()).generateQuestionsBySkill(
        any(), anyString(), anyString(), any(), anyInt(), any(), any(), any());
  }
}
