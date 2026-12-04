package interview.guide.modules.practice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.modules.practice.model.PaperDraftRequest;
import interview.guide.modules.practice.model.PracticeAnswerEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.repository.InterviewAnswerRepository;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class PaperDraftServiceTest {
  private final EvaluationSubmissionService guard = mock(EvaluationSubmissionService.class);
  private final InterviewAnswerRepository answers = mock(InterviewAnswerRepository.class);
  private final InterviewSessionRepository sessions = mock(InterviewSessionRepository.class);
  private final PaperDraftService service = new PaperDraftService(guard, answers, sessions, new ObjectMapper());

  @Test
  @DisplayName("历史试卷答案可读取且不触发写入")
  void readsHistoricalAnswersWithoutWriting() {
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setSourceType("PAPER");
    session.setStatus(PracticeSessionEntity.SessionStatus.EVALUATED);
    session.setAnswersRevision(4);
    PracticeAnswerEntity answer = new PracticeAnswerEntity();
    answer.setQuestionIndex(0);
    answer.setAnswerJson("{\"selectedKeys\":[\"A\",\"C\"],\"text\":\"\"}");
    when(guard.lockForDraftRead("session")).thenReturn(session);
    when(answers.findBySession_SessionIdOrderByQuestionIndex("session")).thenReturn(List.of(answer));

    var result = service.read("session");

    assertThat(result.revision()).isEqualTo(4);
    assertThat(result.answers().getFirst().selectedKeys()).containsExactly("A", "C");
    verify(guard, never()).lockForSubmission(any());
    verify(sessions, never()).save(any());
  }

  @Test
  @DisplayName("旧版本暂存返回服务端答案且不覆盖")
  void staleRevisionReturnsCurrentAnswersWithoutWriting() {
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setSourceType("PAPER");
    session.setAnswersRevision(3);
    PracticeAnswerEntity answer = new PracticeAnswerEntity();
    answer.setQuestionIndex(1);
    answer.setAnswerJson("{\"selectedKeys\":[\"A\",\"C\"],\"text\":\"\"}");
    when(guard.lockForSubmission("session")).thenReturn(session);
    when(answers.findBySession_SessionIdOrderByQuestionIndex("session")).thenReturn(List.of(answer));

    var result = service.save("session", new PaperDraftRequest(2L, List.of()));

    assertThat(result.conflict().revision()).isEqualTo(3);
    assertThat(result.conflict().answers().getFirst().selectedKeys()).containsExactly("A", "C");
    verify(answers, never()).saveAll(any());
    verify(answers, never()).deleteAll(any());
    verify(sessions, never()).save(any());
  }

  @Test
  @DisplayName("清空仅在版本匹配时删除答案并推进版本")
  void clearChecksRevision() {
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setSourceType("PAPER");
    session.setAnswersRevision(2);
    PracticeAnswerEntity answer = new PracticeAnswerEntity();
    when(guard.lockForSubmission("session")).thenReturn(session);
    when(answers.findBySession_SessionIdOrderByQuestionIndex("session")).thenReturn(List.of(answer));

    var result = service.clear("session", 2);

    assertThat(result.saved().revision()).isEqualTo(3);
    verify(answers).deleteAll(List.of(answer));
    verify(sessions).save(session);
  }
}
