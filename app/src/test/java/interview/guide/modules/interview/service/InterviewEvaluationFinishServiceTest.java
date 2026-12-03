package interview.guide.modules.interview.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.InterviewReportDTO;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import interview.guide.modules.practice.service.InterviewPersistenceService;
import interview.guide.modules.quiz.repository.WrongQuestionAttemptEventRepository;
import interview.guide.modules.quiz.service.WrongQuestionBookService;
import java.util.Optional;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class InterviewEvaluationFinishServiceTest {
  private final InterviewSessionRepository sessions = mock(InterviewSessionRepository.class);
  private final InterviewPersistenceService persistence = mock(InterviewPersistenceService.class);
  private final WrongQuestionBookService wrongQuestions = mock(WrongQuestionBookService.class);
  private final WrongQuestionAttemptEventRepository events = mock(WrongQuestionAttemptEventRepository.class);
  private final InterviewEvaluationFinishService service =
      new InterviewEvaluationFinishService(sessions, persistence, wrongQuestions, events);
  private final InterviewReportDTO report = mock(InterviewReportDTO.class);

  @Test
  @DisplayName("题号超出会话范围时拒绝完成评分")
  void outOfRangeQuestionCannotComplete() {
    when(sessions.findBySessionIdForUpdate("session")).thenReturn(Optional.of(processing()));
    when(report.totalQuestions()).thenReturn(1);
    InterviewReportDTO.QuestionEvaluation question = mock(InterviewReportDTO.QuestionEvaluation.class);
    when(question.question()).thenReturn("题目");
    when(question.questionIndex()).thenReturn(1);
    when(report.questionDetails()).thenReturn(List.of(question));

    assertThatThrownBy(() -> service.finish("session", "attempt", report))
        .isInstanceOf(BusinessException.class);
    verify(persistence, never()).saveReport("session", report);
    verify(wrongQuestions, never()).recordAttemptResults("session");
  }

  @Test
  @DisplayName("旧执行不能覆盖当前评分")
  void staleAttemptCannotWrite() {
    when(sessions.findBySessionIdForUpdate("session")).thenReturn(Optional.of(processing()));
    assertThatThrownBy(() -> service.finish("session", "old", report))
        .isInstanceOf(BusinessException.class);
    verify(persistence, never()).saveReport("session", report);
  }

  @Test
  @DisplayName("历史事件存在时保留结果并拒绝重算")
  void existingEventRequiresReview() {
    when(sessions.findBySessionIdForUpdate("session")).thenReturn(Optional.of(processing()));
    when(events.existsBySessionId("session")).thenReturn(true);
    assertThatThrownBy(() -> service.finish("session", "attempt", report))
        .isInstanceOf(BusinessException.class);
    verify(persistence, never()).saveReport("session", report);
  }

  @Test
  @DisplayName("当前评分与错题结果一并收尾")
  void currentAttemptCompletes() {
    PracticeSessionEntity session = processing();
    when(sessions.findBySessionIdForUpdate("session")).thenReturn(Optional.of(session));
    when(report.totalQuestions()).thenReturn(1);
    InterviewReportDTO.QuestionEvaluation question = mock(InterviewReportDTO.QuestionEvaluation.class);
    when(question.question()).thenReturn("题目");
    when(report.questionDetails()).thenReturn(List.of(question));
    service.finish("session", "attempt", report);
    verify(persistence).saveReport("session", report);
    verify(wrongQuestions).recordAttemptResults("session");
    assertThat(session.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.COMPLETED);
  }

  private PracticeSessionEntity processing() {
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setEvaluateStatus(AsyncTaskStatus.PROCESSING);
    session.setEvaluateAttemptId("attempt");
    session.setStatus(PracticeSessionEntity.SessionStatus.COMPLETED);
    session.setTotalQuestions(1);
    return session;
  }
}
