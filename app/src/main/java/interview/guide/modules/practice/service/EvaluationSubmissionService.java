package interview.guide.modules.practice.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class EvaluationSubmissionService {
  private final InterviewSessionRepository sessions;
  private final JdbcTemplate jdbc;

  @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
  public void lockForSubmission(String sessionId) {
    PracticeSessionEntity session = sessions.findBySessionIdForUpdate(sessionId)
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "会话不存在"));
    if (session.getEvaluateTaskId() != null || session.getEvaluateStatus() != null
        || session.getStatus() == PracticeSessionEntity.SessionStatus.COMPLETED
        || session.getStatus() == PracticeSessionEntity.SessionStatus.EVALUATED) {
      throw new BusinessException(ErrorCode.INTERVIEW_ALREADY_COMPLETED);
    }
  }

  @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
  public void prepare(String sessionId) {
    PracticeSessionEntity session = sessions.findBySessionIdForUpdate(sessionId)
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "会话不存在"));
    if (session.getEvaluateTaskId() != null || session.getEvaluateStatus() != null
        || session.getStatus() == PracticeSessionEntity.SessionStatus.EVALUATED) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "已有评分任务，请先人工核对");
    }
    String taskId = UUID.randomUUID().toString();
    session.setEvaluateTaskId(taskId);
    session.setEvaluateStatus(AsyncTaskStatus.PENDING);
    session.setEvaluateError(null);
    sessions.save(session);
    jdbc.update("INSERT INTO interview_evaluation_outbox "
        + "(session_id, evaluate_task_id, created_at) VALUES (?, ?, ?)",
        sessionId, taskId, LocalDateTime.now());
  }
}
