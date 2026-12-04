package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.resume.model.PaperAssetEntity;
import interview.guide.modules.resume.model.PageStatus;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import interview.guide.modules.resume.repository.PaperPageRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class PaperRecognitionPagePublishService {
  private final ResumeRepository papers;
  private final PaperPageRepository pages;
  private final PaperAssetRepository assets;
  private final JdbcTemplate jdbc;
  private final PaperContentGuard contentGuard;
  private final ObjectMapper objectMapper;

  @Transactional(rollbackFor = Exception.class)
  public boolean claim(Long paperId, int pageNo, RecognitionExecution execution, String pageAttemptId) {
    var paper = papers.findByIdForUpdate(paperId).orElse(null);
    if (!isCurrent(paper, execution)) {
      return false;
    }
    contentGuard.assertNoActiveAttempt(paperId);
    return pages.claimPage(paperId, pageNo, pageAttemptId, LocalDateTime.now()) == 1;
  }

  @Transactional(rollbackFor = Exception.class)
  public boolean fail(Long paperId, int pageNo, RecognitionExecution execution,
                      String pageAttemptId, String error) {
    var paper = papers.findByIdForUpdate(paperId).orElse(null);
    if (!isCurrent(paper, execution)) {
      return false;
    }
    return pages.markPageFailedIfClaimed(paperId, pageNo, pageAttemptId, error, LocalDateTime.now()) == 1;
  }

  @Transactional(rollbackFor = Exception.class)
  public int releaseClaims(Long paperId, RecognitionExecution execution, List<String> pageAttemptIds) {
    var paper = papers.findByIdForUpdate(paperId).orElse(null);
    if (!isCurrent(paper, execution) || pageAttemptIds.isEmpty()) {
      return 0;
    }
    return pages.resetClaimedPagesToPending(paperId, pageAttemptIds, LocalDateTime.now());
  }

  @Transactional(rollbackFor = Exception.class)
  public int writeDiagnostic(Long paperId, int pageNo, RecognitionExecution execution,
                             String pageAttemptId, String diagnostic) {
    var paper = papers.findByIdForUpdate(paperId).orElse(null);
    if (!isCurrent(paper, execution)) {
      return 0;
    }
    return pages.writePageDiagnostic(paperId, pageNo, pageAttemptId, diagnostic, LocalDateTime.now());
  }

  @Transactional(rollbackFor = Exception.class)
  public boolean recoverStale(Long paperId, RecognitionExecution execution, LocalDateTime threshold) {
    var paper = papers.findByIdForUpdate(paperId).orElse(null);
    if (!isCurrent(paper, execution) || paper.getRecognitionUpdatedAt() == null
        || !paper.getRecognitionUpdatedAt().isBefore(threshold)) {
      return false;
    }
    LocalDateTime now = LocalDateTime.now();
    int reset = papers.finishRecognitionTask(paperId, execution.taskId(), execution.attemptId(),
        RecognitionStatus.PENDING, null, now);
    if (reset != 1) {
      return false;
    }
    pages.resetProcessingPages(paperId, now);
    jdbc.update("UPDATE paper_recognition_object_candidates SET state = 'PREPARING', lease_until = NULL "
            + "WHERE paper_id = ? AND recognition_task_id = ? AND recognition_attempt_id = ? "
            + "AND owner_id = ? AND state = 'UPLOADING' AND lease_until < ?",
        paperId, execution.taskId(), execution.attemptId(), execution.ownerId(), now);
    return true;
  }

  @Transactional(rollbackFor = Exception.class)
  public boolean prepareRecovery(Long paperId, String taskId, Long ownerId,
                                 LocalDateTime threshold, boolean checkPendingAge, int limit) {
    var paper = papers.findByIdForUpdate(paperId).orElse(null);
    if (paper == null || taskId == null || ownerId == null
        || paper.getRecognitionStatus() != RecognitionStatus.PENDING
        || !Objects.equals(taskId, paper.getRecognitionTaskId())
        || !Objects.equals(ownerId, paper.getRecognitionTaskOwnerId())
        || !Objects.equals(ownerId, paper.getOwnerId())
        || (checkPendingAge && (paper.getRecognitionUpdatedAt() == null
            || !paper.getRecognitionUpdatedAt().isBefore(threshold)))) {
      return false;
    }
    int count = paper.getRecognitionRecoveryCount() + 1;
    paper.setRecognitionRecoveryCount(count);
    paper.setRecognitionUpdatedAt(LocalDateTime.now());
    if (count >= limit) {
      paper.setRecognitionStatus(RecognitionStatus.FAILED);
      paper.setRecognitionError("自动恢复次数达到上限，需要人工处理");
      return false;
    }
    return true;
  }

  private boolean isCurrent(PracticePaperEntity paper, RecognitionExecution execution) {
    return paper != null && execution != null && execution.taskId() != null
        && execution.attemptId() != null && execution.ownerId() != null
        && paper.getRecognitionStatus() == RecognitionStatus.PROCESSING
        && Objects.equals(execution.taskId(), paper.getRecognitionTaskId())
        && Objects.equals(execution.attemptId(), paper.getRecognitionAttemptId())
        && Objects.equals(execution.ownerId(), paper.getRecognitionTaskOwnerId())
        && Objects.equals(execution.ownerId(), paper.getOwnerId());
  }

  @Transactional(rollbackFor = Exception.class)
  public boolean publish(Long paperId, int pageNo, String taskId, String attemptId, Long ownerId,
                         String pageAttemptId, String text, boolean hasFigure, String notes,
                         String model, String geometry, List<PaperAssetEntity> prepared) {
    var paper = papers.findByIdForUpdate(paperId)
        .orElseThrow(() -> new BusinessException(ErrorCode.PAPER_NOT_FOUND));
    if (taskId == null || attemptId == null || ownerId == null || pageAttemptId == null
        || paper.getRecognitionStatus() != RecognitionStatus.PROCESSING
        || !Objects.equals(taskId, paper.getRecognitionTaskId())
        || !Objects.equals(attemptId, paper.getRecognitionAttemptId())
        || !Objects.equals(ownerId, paper.getRecognitionTaskOwnerId())
        || !Objects.equals(ownerId, paper.getOwnerId())
        || !pages.existsByPaperIdAndPageNoAndStatusAndRecognitionAttemptId(
            paperId, pageNo, PageStatus.PROCESSING, pageAttemptId)) {
      return false;
    }
    contentGuard.assertNoActiveAttempt(paperId);
    var page = pages.findByPaperIdAndPageNo(paperId, pageNo)
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "识别页不存在"));
    for (PaperAssetEntity asset : prepared) {
      if (!Objects.equals(asset.getPaperId(), paperId) || !Objects.equals(asset.getPageNo(), pageNo)
          || !Objects.equals(asset.getSourceAttemptId(), pageAttemptId)
          || asset.getStorageKey() == null || asset.getStorageKey().isBlank()) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "识别素材归属不匹配");
      }
      asset.setPageId(page.getId());
    }
    Set<String> expectedKeys = prepared.stream().map(PaperAssetEntity::getStorageKey).collect(Collectors.toSet());
    List<String> verifiedKeys = jdbc.queryForList("SELECT object_key FROM paper_recognition_object_candidates "
            + "WHERE paper_id = ? AND recognition_task_id = ? AND recognition_attempt_id = ? "
            + "AND owner_id = ? AND page_no = ? AND page_attempt_id = ? AND verified = TRUE "
            + "AND state = 'UPLOADED'",
        String.class, paperId, taskId, attemptId, ownerId, pageNo, pageAttemptId);
    if (!verifiedKeys.containsAll(expectedKeys) || expectedKeys.size() != prepared.size()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "识别素材尚未校验");
    }
    LocalDateTime now = LocalDateTime.now();
    if (pages.markPageReadyIfClaimed(paperId, pageNo, pageAttemptId, text, hasFigure,
        notes, model, geometry, now) != 1) {
      return false;
    }
    for (String key : expectedKeys.stream().sorted().toList()) {
      Long publishEpoch = jdbc.queryForObject("SELECT upload_epoch FROM paper_recognition_object_candidates "
              + "WHERE object_key = ? AND paper_id = ? AND recognition_task_id = ? "
              + "AND recognition_attempt_id = ? AND owner_id = ? AND page_no = ? "
              + "AND page_attempt_id = ? AND state = 'UPLOADED' AND verified = TRUE FOR UPDATE",
          Long.class, key, paperId, taskId, attemptId, ownerId, pageNo, pageAttemptId);
      int updated = jdbc.update("UPDATE paper_recognition_object_candidates SET state = 'PUBLISHING' "
              + "WHERE object_key = ? AND paper_id = ? AND recognition_task_id = ? "
              + "AND recognition_attempt_id = ? AND owner_id = ? AND page_no = ? "
              + "AND page_attempt_id = ? AND upload_epoch = ? "
              + "AND state = 'UPLOADED' AND verified = TRUE",
          key, paperId, taskId, attemptId, ownerId, pageNo, pageAttemptId, publishEpoch);
      if (updated != 1) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "识别素材发布状态已变化");
      }
    }
    List<PaperAssetEntity> existing = assets.findByPaperIdOrderByIdAsc(paperId).stream()
        .filter(asset -> Objects.equals(asset.getPageId(), page.getId()))
        .filter(asset -> "ACTIVE".equals(asset.getStatus()))
        .filter(asset -> asset.getSlotSnapshotJson() != null && asset.getSlotKey() != null)
        .toList();
    Map<String, Long> newCounts = prepared.stream()
        .filter(asset -> !"OPTION_ITEM".equals(asset.getKind()))
        .collect(Collectors.groupingBy(asset -> PaperAssetSlotSnapshot.of(asset, objectMapper),
            Collectors.counting()));
    for (PaperAssetEntity asset : prepared) {
      if ("OPTION_ITEM".equals(asset.getKind())) {
        continue;
      }
      String snapshot = PaperAssetSlotSnapshot.of(asset, objectMapper);
      List<PaperAssetEntity> matches = existing.stream()
          .filter(old -> snapshot.equals(old.getSlotSnapshotJson())).toList();
      asset.setSlotSnapshotJson(snapshot);
      if (matches.size() == 1 && newCounts.get(snapshot) == 1) {
        PaperAssetEntity old = matches.getFirst();
        asset.setSlotKey(old.getSlotKey());
        old.setStatus("ORPHANED");
        old.setOrphanReason("SUPERSEDED");
        if ("OPTION_ROW".equals(old.getKind())) {
          assets.supersedeActiveTiles(paperId, old.getAssetKey());
        }
      } else {
        asset.setSlotKey(UUID.randomUUID().toString());
        asset.setSlotUnmatched(true);
      }
    }
    assets.saveAll(existing);
    assets.saveAll(prepared);
    for (String key : expectedKeys.stream().sorted().toList()) {
      int updated = jdbc.update("UPDATE paper_recognition_object_candidates SET state = 'PUBLISHED' "
              + "WHERE object_key = ? AND paper_id = ? AND recognition_task_id = ? "
              + "AND recognition_attempt_id = ? AND owner_id = ? AND page_no = ? "
              + "AND page_attempt_id = ? AND state = 'PUBLISHING' AND verified = TRUE",
          key, paperId, taskId, attemptId, ownerId, pageNo, pageAttemptId);
      if (updated != 1) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "识别素材发布状态已变化");
      }
    }
    papers.incrementContentRevision(paperId, now);
    return true;
  }
}
