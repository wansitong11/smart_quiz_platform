package interview.guide.modules.practice.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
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
  private final EntityManager entityManager;
  private final OwnerScope ownerScope;

  @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
  public PracticeSessionEntity lockForSubmission(String sessionId) {
    return lock(sessionId, false, false);
  }

  @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
  public PracticeSessionEntity lockForDraftRead(String sessionId) {
    return lock(sessionId, false, true);
  }

  private PracticeSessionEntity lock(String sessionId, boolean legacy, boolean readOnly) {
    PracticeSessionEntity snapshot = sessions.findBySessionId(sessionId)
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    Long ownerId = null;
    PracticePaperEntity paper = null;
    if ("PAPER".equals(snapshot.getSourceType())) {
      ownerId = ownerScope.currentUserId();
      if (snapshot.getResumeId() == null) {
        throw new BusinessException(ErrorCode.NOT_FOUND);
      }
      paper = entityManager.find(PracticePaperEntity.class, snapshot.getResumeId(), LockModeType.PESSIMISTIC_WRITE);
      if (paper == null || ownerId == null || !Objects.equals(ownerId, paper.getOwnerId())) {
        throw new BusinessException(ErrorCode.NOT_FOUND);
      }
    }
    PracticeSessionEntity session = sessions.findBySessionIdForUpdate(sessionId)
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "会话不存在"));
    entityManager.refresh(session, LockModeType.PESSIMISTIC_WRITE);
    if ((paper != null && (ownerId == null || !Objects.equals(ownerId, session.getOwnerId())))
        || !Objects.equals(snapshot.getResumeId(), session.getResumeId())
        || !Objects.equals(snapshot.getSourceType(), session.getSourceType())) {
      throw new BusinessException(ErrorCode.NOT_FOUND);
    }
    if (legacy && "PAPER".equals(session.getSourceType())) {
      throw new BusinessException(ErrorCode.PAPER_ANSWER_API_DEPRECATED);
    }
    if (readOnly) {
      return session;
    }
    if (paper != null && !Objects.equals(session.getPaperContentRevision(), paper.getContentRevision())) {
      throw new BusinessException(ErrorCode.PAPER_CONTENT_CHANGED, "试卷内容已更新，请人工处理原有答案");
    }
    if (session.getEvaluateTaskId() != null || session.getEvaluateStatus() != null
        || (session.getStatus() != PracticeSessionEntity.SessionStatus.CREATED
            && session.getStatus() != PracticeSessionEntity.SessionStatus.IN_PROGRESS)) {
      throw new BusinessException(ErrorCode.INTERVIEW_ALREADY_COMPLETED);
    }
    return session;
  }

  @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
  public PracticeSessionEntity lockForLegacySubmission(String sessionId) {
    return lock(sessionId, true, false);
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
    session.setEvaluateTaskOwnerId(session.getOwnerId());
    session.setEvaluateStatus(AsyncTaskStatus.PENDING);
    session.setEvaluateError(null);
    sessions.save(session);
    jdbc.update("INSERT INTO interview_evaluation_outbox "
        + "(session_id, evaluate_task_id, created_at) VALUES (?, ?, ?)",
        sessionId, taskId, LocalDateTime.now());
  }
}
