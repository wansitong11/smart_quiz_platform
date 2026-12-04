package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.modules.resume.model.PaperAssetEntity;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.HashSet;
import java.util.Collections;
import java.time.Instant;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PaperAssetOrphanReportService {
  private final PaperAssetRepository assets;
  private final JdbcTemplate jdbc;
  private final FileStorageService storage;

  public UnregisteredObjectPage reportUnregistered(Long paperId, String taskId, String cursor, int limit) {
    if (paperId == null || paperId <= 0 || taskId == null || !taskId.matches("[A-Za-z0-9_-]{1,64}")) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "试卷或任务标识不合法");
    }
    String prefix = "papers/" + paperId + "/pages/" + taskId + "/";
    var page = storage.listObjects(prefix, cursor, limit);
    var objects = page.objects().stream()
        .filter(object -> object.key() != null && object.key().startsWith(prefix)).toList();
    List<String> keys = objects.stream().map(FileStorageService.StorageObject::key).distinct().toList();
    Set<String> registered = new HashSet<>();
    if (!keys.isEmpty()) {
      String placeholders = String.join(",", Collections.nCopies(keys.size(), "?"));
      String query = "SELECT storage_key AS object_key FROM paper_assets WHERE storage_key IN (" + placeholders
          + ") UNION SELECT image_key AS object_key FROM paper_pages WHERE image_key IN (" + placeholders
          + ") UNION SELECT object_key FROM paper_recognition_object_candidates WHERE object_key IN ("
          + placeholders + ") UNION SELECT object_key FROM paper_input_object_candidates WHERE object_key IN ("
          + placeholders + ")";
      List<Object> parameters = new ArrayList<>();
      parameters.addAll(keys);
      parameters.addAll(keys);
      parameters.addAll(keys);
      parameters.addAll(keys);
      registered.addAll(jdbc.queryForList(query, String.class, parameters.toArray()));
    }
    List<UnregisteredObject> unregistered = objects.stream()
        .filter(object -> !registered.contains(object.key()))
        .map(object -> new UnregisteredObject(object.key(), object.size(), object.lastModified(),
            object.etag(), "UNREGISTERED_OBJECT", false))
        .toList();
    return new UnregisteredObjectPage(paperId, taskId, prefix, unregistered,
        page.nextContinuationToken(), page.truncated(), true);
  }

  @Transactional(readOnly = true)
  public List<OrphanReport> report(Long paperId) {
    List<PaperAssetEntity> rows = assets.findByPaperIdOrderByIdAsc(paperId);
    Map<String, PaperAssetEntity> byKey = rows.stream().collect(Collectors.toMap(
        PaperAssetEntity::getAssetKey, Function.identity()));
    Map<Long, Integer> pageNumbers = jdbc.query("SELECT id, page_no FROM paper_pages WHERE paper_id = ?",
        (result, row) -> Map.entry(result.getLong(1), result.getInt(2)), paperId).stream()
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    Map<String, Origin> origins = jdbc.query("SELECT object_key, page_attempt_id, "
            + "recognition_task_id, recognition_attempt_id, owner_id, state "
            + "FROM paper_recognition_object_candidates WHERE paper_id = ? "
            + "AND verified = TRUE AND state IN ('PUBLISHED', 'UPLOADED')",
        (result, row) -> Map.entry(result.getString(1), new Origin(result.getString(2),
            result.getString(3), result.getString(4), result.getLong(5), result.getString(6))),
        paperId).stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    List<OrphanReport> reports = new ArrayList<>();
    for (PaperAssetEntity asset : rows) {
      boolean derived = "OPTION_ITEM".equals(asset.getKind());
      PaperAssetEntity parent = derived ? byKey.get(asset.getParentKey()) : asset;
      Origin origin = parent == null || parent.getStorageKey() == null
          ? null : origins.get(parent.getStorageKey());
      if (parent == null || !Objects.equals(parent.getPaperId(), paperId)
          || origin == null || !Objects.equals(origin.pageAttemptId(), parent.getSourceAttemptId())
          || !Objects.equals(asset.getSourceAttemptId(), parent.getSourceAttemptId())) {
        origin = null;
      }
      boolean complete = origin != null && "PUBLISHED".equals(origin.state())
          && asset.getContentSha256() != null && asset.getContentSha256().matches("[0-9a-f]{64}")
          && asset.getContentLength() != null && asset.getContentLength() > 0;
      boolean pageMatches = asset.getPageId() != null && asset.getPageNo() != null
          && Objects.equals(pageNumbers.get(asset.getPageId()), asset.getPageNo());
      if (!"ACTIVE".equals(asset.getStatus()) || !complete || asset.isSlotUnmatched()
          || !pageMatches) {
        String reason = asset.getOrphanReason() != null ? asset.getOrphanReason()
            : !pageMatches ? "PAGE_MISMATCH"
            : asset.isSlotUnmatched() ? "SLOT_UNMATCHED" : "METADATA_INCOMPLETE";
        reports.add(new OrphanReport(paperId, asset.getPageNo(), asset.getStorageKey(),
            asset.getKind(), derived ? "PARENT_ASSET" : "ASSET", reason,
            origin == null ? null : origin.taskId(), origin == null ? null : origin.attemptId(),
            origin == null ? null : origin.ownerId(), asset.getContentSha256(),
            asset.getContentLength(), complete));
      }
    }
    reports.addAll(jdbc.query("SELECT page_no, image_key FROM paper_pages WHERE paper_id = ? "
            + "AND image_key IS NOT NULL AND NOT EXISTS (SELECT 1 FROM "
            + "paper_recognition_object_candidates candidate WHERE candidate.paper_id = paper_pages.paper_id "
            + "AND candidate.object_key = paper_pages.image_key)",
        (result, row) -> new OrphanReport(paperId, result.getObject(1, Integer.class), result.getString(2),
            "PAGE_IMAGE", "PAGE", "LEGACY_METADATA", null, null, null, null, null, false), paperId));
    reports.addAll(jdbc.query("SELECT page_no, object_key, recognition_task_id, recognition_attempt_id, "
            + "owner_id, sha256, content_length, verified, state, orphan_reason "
            + "FROM paper_recognition_object_candidates candidate WHERE paper_id = ? "
            + "AND NOT EXISTS (SELECT 1 FROM paper_assets asset WHERE asset.paper_id = candidate.paper_id "
            + "AND asset.storage_key = candidate.object_key) "
            + "AND NOT EXISTS (SELECT 1 FROM paper_pages page WHERE page.paper_id = candidate.paper_id "
            + "AND page.image_key = candidate.object_key)",
        (result, row) -> new OrphanReport(paperId, result.getObject(1, Integer.class), result.getString(2),
            "OBJECT", "RECOGNITION_CANDIDATE", result.getString(10) == null
                ? "UNREFERENCED_CANDIDATE" : result.getString(10),
            result.getString(3), result.getString(4), result.getLong(5), result.getString(6),
            result.getLong(7), result.getBoolean(8) && "PUBLISHED".equals(result.getString(9))), paperId));
    return List.copyOf(reports);
  }

  private record Origin(String pageAttemptId, String taskId, String attemptId,
                        Long ownerId, String state) {
  }

  public record OrphanReport(Long paperId, Integer pageNo, String objectKey, String kind,
                             String source, String reason, String taskId, String attemptId,
                             Long ownerId, String sha256, Long length, boolean metadataComplete) {
  }

  public record UnregisteredObjectPage(Long paperId, String taskId, String prefix,
                                       List<UnregisteredObject> objects, String nextCursor,
                                       boolean truncated, boolean dryRun) {
    public UnregisteredObjectPage {
      objects = List.copyOf(objects);
      dryRun = true;
    }
  }

  public record UnregisteredObject(String objectKey, long length, Instant lastModified,
                                    String etag, String reason, boolean metadataComplete) {
    public UnregisteredObject {
      metadataComplete = false;
    }
  }
}
