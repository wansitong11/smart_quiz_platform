package interview.guide.modules.interview.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.InterviewReportDTO;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import interview.guide.modules.practice.service.InterviewPersistenceService;
import interview.guide.modules.quiz.repository.WrongQuestionAttemptEventRepository;
import interview.guide.modules.quiz.service.WrongQuestionBookService;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class InterviewEvaluationFinishService {
  private final InterviewSessionRepository sessionRepository;
  private final InterviewPersistenceService persistenceService;
  private final WrongQuestionBookService wrongQuestionBookService;
  private final WrongQuestionAttemptEventRepository attemptEventRepository;

  @Transactional(rollbackFor = Exception.class)
  public void finish(String sessionId, String attemptId, InterviewReportDTO report) {
    PracticeSessionEntity session = sessionRepository.findBySessionIdForUpdate(sessionId)
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "会话不存在"));
    if (session.getEvaluateStatus() != AsyncTaskStatus.PROCESSING
        || !Objects.equals(session.getEvaluateAttemptId(), attemptId)) {
      throw new BusinessException(ErrorCode.INTERNAL_ERROR, "批改任务执行权已失效");
    }
    if (session.getStatus() == PracticeSessionEntity.SessionStatus.EVALUATED
        || attemptEventRepository.existsBySessionId(sessionId)) {
      throw new BusinessException(ErrorCode.INTERNAL_ERROR, "已有历史批改结果，请先人工核对");
    }
    if (report == null || report.questionDetails() == null || report.totalQuestions() <= 0
        || session.getTotalQuestions() == null
        || report.totalQuestions() != session.getTotalQuestions()
        || report.questionDetails().size() != report.totalQuestions()
        || report.questionDetails().stream().anyMatch(item -> item == null
            || item.question() == null || item.question().isBlank()
            || item.questionIndex() < 0 || item.questionIndex() >= report.totalQuestions())
        || report.questionDetails().stream().map(InterviewReportDTO.QuestionEvaluation::questionIndex)
            .distinct().count() != report.totalQuestions()) {
      throw new BusinessException(ErrorCode.INTERVIEW_EVALUATION_FAILED, "批改结果不完整，请重新触发");
    }
    persistenceService.saveReport(sessionId, report);
    wrongQuestionBookService.recordAttemptResults(sessionId);
    session.setEvaluateStatus(AsyncTaskStatus.COMPLETED);
    session.setEvaluateError(null);
    sessionRepository.save(session);
  }
}
