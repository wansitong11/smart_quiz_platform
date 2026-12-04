package interview.guide.modules.resume.service;

import interview.guide.modules.resume.model.PaperAssetEntity;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
}
