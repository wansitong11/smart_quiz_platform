package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.modules.resume.log.PaperFlowLog;
import interview.guide.modules.resume.model.PaperAssetEntity;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PaperOptionTileWriteService {
  private final PaperAssetRepository assets;
  private final ResumeRepository papers;
  private final FileStorageService storage;
  private final JdbcTemplate jdbc;
  private final TransactionalExecutor transactions;

  @Transactional
  public void updateCutOffsets(Long paperId, String parentKey, String sourceAttemptId,
                               String cutOffsets) {
    lockOwner(paperId);
    PaperAssetEntity current = assets.findByPaperIdAndAssetKeyAndStatus(paperId, parentKey, "ACTIVE")
        .orElse(null);
    if (current == null || !"OPTION_ROW".equals(current.getKind())
        || !Objects.equals(current.getSourceAttemptId(), sourceAttemptId)) {
      PaperFlowLog.warn("ASSET_CUT_OFFSETS_STALE_REPORT_ONLY paperId={}, key={}", paperId, parentKey);
      return;
    }
    current.setCutOffsets(cutOffsets);
    assets.save(current);
  }

  @Transactional
  public void supersedeExcept(Long paperId, String parentKey, List<String> retainedKeys) {
    lockOwner(paperId);
    List<PaperAssetEntity> superseded = assets
        .findByPaperIdAndParentKeyAndKindOrderByIdAsc(paperId, parentKey, "OPTION_ITEM").stream()
        .filter(tile -> "ACTIVE".equals(tile.getStatus()))
        .filter(tile -> !retainedKeys.contains(tile.getAssetKey()))
        .toList();
    for (PaperAssetEntity tile : superseded) {
      tile.setStatus("ORPHANED");
      tile.setOrphanReason("SUPERSEDED");
    }
    assets.saveAll(superseded);
    PaperFlowLog.event("ASSET_OPTION_TILES_SUPERSEDED paperId={}, parentKey={}, count={}",
        paperId, parentKey, superseded.size());
  }

  @Transactional(propagation = Propagation.NEVER)
  public PaperAssetEntity save(Long paperId, int pageNo, String key, String parentKey,
                              byte[] bytes, int width, int height, String sourceAttemptId) {
    if (bytes == null || bytes.length == 0 || key == null || parentKey == null
        || !key.startsWith(parentKey + ":") || sourceAttemptId == null) {
      throw conflict(paperId, key);
    }
    byte[] snapshot = bytes.clone();
    String digest = storage.sha256Hex(snapshot);
    Preparation preparation = transactions.callRequiresNew(() -> {
      Long ownerId = lockOwner(paperId);
      PaperAssetEntity existing = existing(paperId, key, parentKey, sourceAttemptId,
          digest, snapshot.length);
      if (existing != null) {
        return new Preparation(existing, null, null);
      }
      PaperAssetEntity parent = requireParent(paperId, pageNo, parentKey, sourceAttemptId);
      Origin origin = requireOrigin(parent, ownerId);
      String objectKey = storage.generateStorageKey(paperId + "-" + key + ".jpg",
          "papers/" + paperId + "/assets", digest);
      jdbc.update("INSERT INTO paper_recognition_object_candidates "
              + "(object_key, paper_id, recognition_task_id, recognition_attempt_id, owner_id, "
              + "page_no, page_attempt_id, sha256, content_length, verified, state, "
              + "upload_epoch, lease_until, created_at) "
              + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE, 'PREPARING', 0, NULL, ?)",
          objectKey, paperId, origin.taskId(), origin.attemptId(), ownerId, pageNo,
          sourceAttemptId, digest, snapshot.length, LocalDateTime.now());
      if (jdbc.update("UPDATE paper_recognition_object_candidates SET state = 'UPLOADING', "
              + "upload_epoch = 1, lease_until = ? WHERE object_key = ? AND state = 'PREPARING' "
              + "AND upload_epoch = 0", LocalDateTime.now().plusMinutes(10), objectKey) != 1) {
        throw conflict(paperId, key);
      }
      return new Preparation(null, objectKey, origin);
    });
    if (preparation.existing() != null) {
      return preparation.existing();
    }
    storage.uploadBytesAtKey(preparation.objectKey(), snapshot, "image/jpeg", digest);
    return transactions.callRequiresNew(() -> {
      Long ownerId = lockOwner(paperId);
      PaperAssetEntity parent = requireParent(paperId, pageNo, parentKey, sourceAttemptId);
      if (!preparation.origin().equals(requireOrigin(parent, ownerId))) {
        throw conflict(paperId, key);
      }
      if (jdbc.update("UPDATE paper_recognition_object_candidates SET state = 'UPLOADED', "
              + "verified = TRUE, lease_until = NULL WHERE object_key = ? AND paper_id = ? "
              + "AND recognition_task_id = ? AND recognition_attempt_id = ? AND owner_id = ? "
              + "AND page_attempt_id = ? AND sha256 = ? AND content_length = ? "
              + "AND state = 'UPLOADING' AND upload_epoch = 1 AND lease_until > ?",
          preparation.objectKey(), paperId, preparation.origin().taskId(),
          preparation.origin().attemptId(), ownerId, sourceAttemptId, digest, snapshot.length,
          LocalDateTime.now()) != 1) {
        throw conflict(paperId, key);
      }
      PaperAssetEntity concurrent = existing(paperId, key, parentKey, sourceAttemptId,
          digest, snapshot.length);
      if (concurrent != null) {
        PaperFlowLog.warn("ASSET_TILE_CANDIDATE_REPORT_ONLY paperId={}, objectKey={}",
            paperId, preparation.objectKey());
        return concurrent;
      }
      if (jdbc.update("UPDATE paper_recognition_object_candidates SET state = 'PUBLISHING' "
              + "WHERE object_key = ? AND state = 'UPLOADED' AND upload_epoch = 1 "
              + "AND verified = TRUE", preparation.objectKey()) != 1) {
        throw conflict(paperId, key);
      }
      PaperAssetEntity entity = new PaperAssetEntity();
      entity.setPaperId(paperId);
      entity.setPageNo(parent.getPageNo());
      entity.setPageId(parent.getPageId());
      entity.setAssetKey(key);
      entity.setSourceAttemptId(sourceAttemptId);
      entity.setParentKey(parentKey);
      entity.setKind("OPTION_ITEM");
      entity.setRole("OPTIONS");
      entity.setStorageKey(preparation.objectKey());
      entity.setContentSha256(digest);
      entity.setContentLength((long) snapshot.length);
      entity.setWidth(width);
      entity.setHeight(height);
      PaperAssetEntity saved = assets.save(entity);
      if (jdbc.update("UPDATE paper_recognition_object_candidates SET state = 'PUBLISHED' "
              + "WHERE object_key = ? AND state = 'PUBLISHING' AND upload_epoch = 1 "
              + "AND verified = TRUE", preparation.objectKey()) != 1) {
        throw conflict(paperId, key);
      }
      return saved;
    });
  }

  private Long lockOwner(Long paperId) {
    var paper = papers.findByIdForUpdate(paperId)
        .orElseThrow(() -> new BusinessException(ErrorCode.PAPER_NOT_FOUND));
    if (paper.getOwnerId() == null) {
      throw conflict(paperId, null);
    }
    return paper.getOwnerId();
  }

  private PaperAssetEntity existing(Long paperId, String key, String parentKey,
                                    String sourceAttemptId, String digest, long length) {
    PaperAssetEntity entity = assets.findByPaperIdAndAssetKeyAndStatus(paperId, key, "ACTIVE")
        .orElse(null);
    if (entity != null) {
      if (!Objects.equals(digest, entity.getContentSha256())
          || !Objects.equals(length, entity.getContentLength())
          || !Objects.equals(parentKey, entity.getParentKey())
          || !Objects.equals(sourceAttemptId, entity.getSourceAttemptId())
          || !"OPTION_ITEM".equals(entity.getKind())
          || entity.getStorageKey() == null || entity.getStorageKey().isBlank()) {
        throw conflict(paperId, key);
      }
      return entity;
    }
    if (assets.findByPaperIdAndAssetKey(paperId, key).isPresent()) {
      throw conflict(paperId, key);
    }
    return null;
  }

  private PaperAssetEntity requireParent(Long paperId, int pageNo, String parentKey,
                                         String sourceAttemptId) {
    PaperAssetEntity parent = assets.findByPaperIdAndAssetKeyAndStatus(paperId, parentKey, "ACTIVE")
        .orElseThrow(() -> conflict(paperId, parentKey));
    if (!"OPTION_ROW".equals(parent.getKind()) || parent.getPageId() == null
        || !Objects.equals(parent.getPageNo(), pageNo)
        || !Objects.equals(parent.getSourceAttemptId(), sourceAttemptId)) {
      throw conflict(paperId, parentKey);
    }
    return parent;
  }

  private Origin requireOrigin(PaperAssetEntity parent, Long ownerId) {
    List<Origin> origins = jdbc.query("SELECT recognition_task_id, recognition_attempt_id, owner_id "
            + "FROM paper_recognition_object_candidates WHERE object_key = ? AND paper_id = ? "
            + "AND page_attempt_id = ? AND verified = TRUE AND state = 'PUBLISHED'",
        (result, row) -> new Origin(result.getString(1), result.getString(2), result.getLong(3)),
        parent.getStorageKey(), parent.getPaperId(), parent.getSourceAttemptId());
    if (origins.size() != 1 || !Objects.equals(origins.getFirst().ownerId(), ownerId)) {
      throw conflict(parent.getPaperId(), parent.getAssetKey());
    }
    return origins.getFirst();
  }

  private BusinessException conflict(Long paperId, String key) {
    PaperFlowLog.warn("ASSET_TILE_CONFLICT_REPORT_ONLY paperId={}, key={}", paperId, key);
    return new BusinessException(ErrorCode.BAD_REQUEST, "切片内容或归属无法证明，保留旧资源并报告");
  }

  private record Origin(String taskId, String attemptId, Long ownerId) {
  }

  private record Preparation(PaperAssetEntity existing, String objectKey, Origin origin) {
  }
}
