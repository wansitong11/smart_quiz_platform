package interview.guide.modules.voiceinterview.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.voiceinterview.model.OralPracticeEvaluationEntity;
import interview.guide.modules.voiceinterview.model.OralPracticeSessionEntity;
import interview.guide.modules.voiceinterview.repository.VoiceEvaluationVersionRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewSessionRepository;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class VoiceEvaluationFinishServiceTest {
  private final VoiceInterviewSessionRepository sessions = mock(VoiceInterviewSessionRepository.class);
  private final VoiceEvaluationVersionRepository versions = mock(VoiceEvaluationVersionRepository.class);
  private final ObjectMapper mapper = mock(ObjectMapper.class);
  private final VoiceEvaluationFinishService service = new VoiceEvaluationFinishService(sessions, versions, mapper);

  @Test
  @DisplayName("旧代次不能写入新评估")
  void staleAttemptCannotWrite() {
    when(sessions.findByIdForUpdate(1L)).thenReturn(Optional.of(processing()));
    assertThatThrownBy(() -> service.finish(1L, "old", result()))
        .isInstanceOf(BusinessException.class);
    verify(versions, never()).save(any());
  }

  @Test
  @DisplayName("空对话结果不能标完成")
  void emptyResultCannotComplete() {
    when(sessions.findByIdForUpdate(1L)).thenReturn(Optional.of(processing()));
    OralPracticeEvaluationEntity result = result();
    result.setQuestionEvaluationsJson("[]");
    assertThatThrownBy(() -> service.finish(1L, "current", result))
        .isInstanceOf(BusinessException.class);
    verify(versions, never()).save(any());
  }

  @Test
  @DisplayName("当前代次写新版本并更新完成指针")
  void currentAttemptCommitsVersion() {
    OralPracticeSessionEntity session = processing();
    OralPracticeEvaluationEntity result = result();
    when(sessions.findByIdForUpdate(1L)).thenReturn(Optional.of(session));
    when(mapper.writeValueAsString(result)).thenReturn("{}");
    service.finish(1L, "current", result);
    verify(versions).save(any());
    assertThat(session.getEvaluateCompletedAttemptId()).isEqualTo("current");
    assertThat(session.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.COMPLETED);
  }

  private OralPracticeSessionEntity processing() {
    return OralPracticeSessionEntity.builder().id(1L).evaluateStatus(AsyncTaskStatus.PROCESSING)
        .evaluateAttemptId("current").evaluateCompletedAttemptId("previous").build();
  }

  private OralPracticeEvaluationEntity result() {
    return OralPracticeEvaluationEntity.builder().overallFeedback("反馈")
        .questionEvaluationsJson("[{}]").build();
  }
}
