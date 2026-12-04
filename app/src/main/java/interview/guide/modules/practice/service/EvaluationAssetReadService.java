package interview.guide.modules.practice.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.PaperNode;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.port.PaperAssetPort;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
@Slf4j
@RequiredArgsConstructor
public class EvaluationAssetReadService {
  private final InterviewSessionRepository sessions;
  private final PaperAssetPort assets;
  private final ObjectMapper objectMapper;

  public Optional<PaperAssetPort.Asset> find(Long paperId, String assetKey, EvaluationAccess access) {
    if (access == null || access.taskId() == null || access.attemptId() == null || assetKey == null) {
      return Optional.empty();
    }
    var session = sessions.findBySessionId(access.sessionId()).orElse(null);
    if (session == null || session.getEvaluateTaskOwnerId() == null
        || !Objects.equals(session.getOwnerId(), session.getEvaluateTaskOwnerId())
        || !Objects.equals(session.getEvaluateTaskId(), access.taskId())
        || !Objects.equals(session.getEvaluateAttemptId(), access.attemptId())
        || session.getEvaluateStatus() != AsyncTaskStatus.PROCESSING
        || paperId == null || !Objects.equals(session.getResumeId(), paperId)) {
      log.warn("评分素材归属无法证明，仅报告: sessionId={}, assetKey={}", access.sessionId(), assetKey);
      return Optional.empty();
    }
    try {
      PaperTree tree = PaperTree.parse(objectMapper, session.getPaperJson());
      if (references(tree.root(), assetKey)) {
        return assets.findForRead(paperId, assetKey);
      }
    } catch (BusinessException exception) {
      log.warn("评分素材快照不可读，仅报告: sessionId={}", access.sessionId(), exception);
      return Optional.empty();
    }
    log.warn("评分素材未被会话快照引用，仅报告: sessionId={}, assetKey={}", access.sessionId(), assetKey);
    return Optional.empty();
  }

  private boolean references(PaperNode node, String assetKey) {
    if (node == null) {
      return false;
    }
    if (node.meta() != null && node.meta().assetIds() != null && node.meta().assetIds().contains(assetKey)) {
      return true;
    }
    if (node.question() != null && node.question().options() != null
        && node.question().options().stream().anyMatch(option -> assetKey.equals(option.assetId()))) {
      return true;
    }
    return node.safeChildren().stream().anyMatch(child -> references(child, assetKey));
  }

  public record EvaluationAccess(String sessionId, String taskId, String attemptId) {
  }
}
