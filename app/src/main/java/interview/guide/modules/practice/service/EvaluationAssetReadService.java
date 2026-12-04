package interview.guide.modules.practice.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.PaperNode;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.port.PaperAssetPort;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import java.util.Objects;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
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

  public Optional<AuthorizedAssets> authorize(EvaluationAccess access) {
    if (access == null || access.taskId() == null || access.attemptId() == null) {
      return Optional.empty();
    }
    var session = sessions.findBySessionId(access.sessionId()).orElse(null);
    if (session == null || session.getEvaluateTaskOwnerId() == null
        || !Objects.equals(session.getOwnerId(), session.getEvaluateTaskOwnerId())
        || !Objects.equals(session.getEvaluateTaskId(), access.taskId())
        || !Objects.equals(session.getEvaluateAttemptId(), access.attemptId())
        || session.getEvaluateStatus() != AsyncTaskStatus.PROCESSING
        || session.getResumeId() == null) {
      log.warn("评分素材归属无法证明，仅报告: sessionId={}", access.sessionId());
      return Optional.empty();
    }
    try {
      PaperTree tree = PaperTree.parse(objectMapper, session.getPaperJson());
      Set<String> references = new LinkedHashSet<>();
      collect(tree.root(), references);
      return Optional.of(new AuthorizedAssets(session.getResumeId(), Set.copyOf(references)));
    } catch (BusinessException exception) {
      log.warn("评分素材快照不可读，仅报告: sessionId={}", access.sessionId(), exception);
      return Optional.empty();
    }
  }

  public Optional<PaperAssetPort.Asset> find(AuthorizedAssets authorized, String assetKey) {
    if (authorized == null || assetKey == null || !authorized.references.contains(assetKey)) {
      log.warn("评分素材未被会话快照引用，仅报告: assetKey={}", assetKey);
      return Optional.empty();
    }
    return assets.findForGrading(authorized.paperId, assetKey);
  }

  private void collect(PaperNode node, Set<String> references) {
    if (node == null) {
      return;
    }
    if (node.meta() != null && node.meta().assetIds() != null) {
      node.meta().assetIds().stream().filter(Objects::nonNull).forEach(references::add);
    }
    if (node.question() != null && node.question().options() != null) {
      node.question().options().stream().map(option -> option.assetId())
          .filter(Objects::nonNull).forEach(references::add);
    }
    node.safeChildren().forEach(child -> collect(child, references));
  }

  public static final class AuthorizedAssets {
    private final Long paperId;
    private final Set<String> references;

    private AuthorizedAssets(Long paperId, Set<String> references) {
      this.paperId = paperId;
      this.references = references;
    }
  }

  public record EvaluationAccess(String sessionId, String taskId, String attemptId) {
  }
}
