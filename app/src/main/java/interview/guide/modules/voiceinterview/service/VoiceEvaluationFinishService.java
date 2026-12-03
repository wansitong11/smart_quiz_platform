package interview.guide.modules.voiceinterview.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.voiceinterview.model.OralPracticeEvaluationEntity;
import interview.guide.modules.voiceinterview.model.OralPracticeSessionEntity;
import interview.guide.modules.voiceinterview.model.VoiceEvaluationVersionEntity;
import interview.guide.modules.voiceinterview.repository.VoiceEvaluationVersionRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewSessionRepository;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class VoiceEvaluationFinishService {
  private final VoiceInterviewSessionRepository sessions;
  private final VoiceEvaluationVersionRepository versions;
  private final ObjectMapper objectMapper;

  @Transactional(rollbackFor = Exception.class)
  public void finish(Long sessionId, String attemptId, OralPracticeEvaluationEntity result) {
    OralPracticeSessionEntity session = sessions.findByIdForUpdate(sessionId)
        .orElseThrow(() -> new BusinessException(ErrorCode.VOICE_SESSION_NOT_FOUND, "会话不存在"));
    if (session.getEvaluateStatus() != AsyncTaskStatus.PROCESSING
        || !Objects.equals(session.getEvaluateAttemptId(), attemptId)) {
      throw new BusinessException(ErrorCode.VOICE_EVALUATION_FAILED, "语音评估执行权已失效");
    }
    if (result.getOverallFeedback() == null || result.getOverallFeedback().isBlank()
        || result.getQuestionEvaluationsJson() == null || result.getQuestionEvaluationsJson().isBlank()
        || "[]".equals(result.getQuestionEvaluationsJson().trim())) {
      throw new BusinessException(ErrorCode.VOICE_EVALUATION_FAILED, "评估结果不完整，请重新触发");
    }
    VoiceEvaluationVersionEntity version = new VoiceEvaluationVersionEntity();
    version.setSessionId(sessionId);
    version.setAttemptId(attemptId);
    version.setResultJson(objectMapper.writeValueAsString(result));
    versions.save(version);
    session.setEvaluateCompletedAttemptId(attemptId);
    session.setEvaluateStatus(AsyncTaskStatus.COMPLETED);
    session.setEvaluateError(null);
    sessions.save(session);
  }
}
