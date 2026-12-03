package interview.guide.modules.interview.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import interview.guide.modules.practice.service.EvaluationSubmissionService;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class EvaluationSubmissionServiceTest {
  private final InterviewSessionRepository sessions = mock(InterviewSessionRepository.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final EvaluationSubmissionService service = new EvaluationSubmissionService(sessions, jdbc);

  @Test
  @DisplayName("评分任务与待投递记录使用相同逻辑标识")
  void preparesTaskAndOutbox() {
    PracticeSessionEntity session = new PracticeSessionEntity();
    when(sessions.findBySessionIdForUpdate("session")).thenReturn(Optional.of(session));
    service.prepare("session");
    assertThat(session.getEvaluateTaskId()).isNotBlank();
    assertThat(session.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.PENDING);
    verify(jdbc).update(anyString(), org.mockito.ArgumentMatchers.eq("session"),
        org.mockito.ArgumentMatchers.eq(session.getEvaluateTaskId()), any());
  }

  @Test
  @DisplayName("旧的未知归属评分不自动覆盖")
  void preservesLegacyTask() {
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setEvaluateStatus(AsyncTaskStatus.PENDING);
    when(sessions.findBySessionIdForUpdate("session")).thenReturn(Optional.of(session));
    assertThatThrownBy(() -> service.prepare("session")).isInstanceOf(BusinessException.class);
    verify(jdbc, never()).update(anyString(), any(), any(), any());
  }
}
