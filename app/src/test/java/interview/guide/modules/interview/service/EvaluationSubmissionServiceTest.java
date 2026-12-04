package interview.guide.modules.interview.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import interview.guide.modules.practice.service.EvaluationSubmissionService;
import java.util.Optional;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class EvaluationSubmissionServiceTest {
  private final InterviewSessionRepository sessions = mock(InterviewSessionRepository.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final EntityManager entityManager = mock(EntityManager.class);
  private final OwnerScope ownerScope = mock(OwnerScope.class);
  private final EvaluationSubmissionService service =
      new EvaluationSubmissionService(sessions, jdbc, entityManager, ownerScope);

  @Test
  @DisplayName("评分任务与待投递记录使用相同逻辑标识")
  void preparesTaskAndOutbox() {
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setOwnerId(42L);
    when(sessions.findBySessionIdForUpdate("session")).thenReturn(Optional.of(session));
    service.prepare("session");
    assertThat(session.getEvaluateTaskId()).isNotBlank();
    assertThat(session.getEvaluateTaskOwnerId()).isEqualTo(42L);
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

  @Test
  @DisplayName("试卷答案写入先锁试卷再锁会话")
  void locksPaperBeforeSession() {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setId(7L);
    paper.setOwnerId(42L);
    paper.setContentRevision(3L);
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setResumeId(7L);
    session.setOwnerId(42L);
    session.setSourceType("PAPER");
    session.setPaperContentRevision(3L);
    when(ownerScope.currentUserId()).thenReturn(42L);
    when(sessions.findBySessionId("session")).thenReturn(Optional.of(session));
    when(entityManager.find(PracticePaperEntity.class, 7L, LockModeType.PESSIMISTIC_WRITE)).thenReturn(paper);
    when(sessions.findBySessionIdForUpdate("session")).thenReturn(Optional.of(session));

    service.lockForSubmission("session");

    var order = inOrder(entityManager, sessions);
    order.verify(sessions).findBySessionId("session");
    order.verify(entityManager).find(PracticePaperEntity.class, 7L, LockModeType.PESSIMISTIC_WRITE);
    order.verify(sessions).findBySessionIdForUpdate("session");
  }

  @Test
  @DisplayName("不能为其他用户的会话写答案")
  void rejectsAnotherOwnersSession() {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setOwnerId(99L);
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setOwnerId(99L);
    session.setResumeId(7L);
    session.setSourceType("PAPER");
    when(ownerScope.currentUserId()).thenReturn(42L);
    when(sessions.findBySessionId("session")).thenReturn(Optional.of(session));
    when(entityManager.find(PracticePaperEntity.class, 7L, LockModeType.PESSIMISTIC_WRITE)).thenReturn(paper);

    assertThatThrownBy(() -> service.lockForSubmission("session"))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> service.lockForDraftRead("session"))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  @DisplayName("所有者可以只读内容版本已过期的已完成答案")
  void ownerCanReadHistoricalAnswers() {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setOwnerId(42L);
    paper.setContentRevision(4L);
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setResumeId(7L);
    session.setOwnerId(42L);
    session.setSourceType("PAPER");
    session.setPaperContentRevision(3L);
    session.setStatus(PracticeSessionEntity.SessionStatus.EVALUATED);
    when(ownerScope.currentUserId()).thenReturn(42L);
    when(sessions.findBySessionId("session")).thenReturn(Optional.of(session));
    when(entityManager.find(PracticePaperEntity.class, 7L, LockModeType.PESSIMISTIC_WRITE)).thenReturn(paper);
    when(sessions.findBySessionIdForUpdate("session")).thenReturn(Optional.of(session));

    assertThat(service.lockForDraftRead("session")).isSameAs(session);
    assertThatThrownBy(() -> service.lockForSubmission("session")).isInstanceOf(BusinessException.class);
  }

  @Test
  @DisplayName("试卷旧作答入口返回迁移错误")
  void rejectsLegacyPaperWrites() {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setId(7L);
    paper.setOwnerId(42L);
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setResumeId(7L);
    session.setOwnerId(42L);
    session.setSourceType("PAPER");
    when(ownerScope.currentUserId()).thenReturn(42L);
    when(sessions.findBySessionId("session")).thenReturn(Optional.of(session));
    when(entityManager.find(PracticePaperEntity.class, 7L, LockModeType.PESSIMISTIC_WRITE)).thenReturn(paper);
    when(sessions.findBySessionIdForUpdate("session")).thenReturn(Optional.of(session));

    assertThatThrownBy(() -> service.lockForLegacySubmission("session"))
        .isInstanceOfSatisfying(BusinessException.class,
            error -> assertThat(error.getCode()).isEqualTo(ErrorCode.PAPER_ANSWER_API_DEPRECATED.getCode()));
  }

  @Test
  @DisplayName("普通及知识库会话保留旧作答入口")
  void allowsLegacyNonPaperWrites() {
    PracticeSessionEntity session = new PracticeSessionEntity();
    when(sessions.findBySessionId("session")).thenReturn(Optional.of(session));
    when(sessions.findBySessionIdForUpdate("session")).thenReturn(Optional.of(session));
    for (String source : new String[] {"NORMAL", "KNOWLEDGE_BASE", null}) {
      session.setSourceType(source);
      assertThat(service.lockForLegacySubmission("session")).isSameAs(session);
    }
  }
}
