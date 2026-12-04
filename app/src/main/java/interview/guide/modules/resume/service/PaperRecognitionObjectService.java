package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.resume.model.PageStatus;
import interview.guide.modules.resume.repository.PaperPageRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.time.LocalDateTime;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class PaperRecognitionObjectService {
  private final FileStorageService storage;
  private final ResumeRepository papers;
  private final PaperPageRepository pages;
  private final JdbcTemplate jdbc;
  private final TransactionalExecutor transactions;

  public String uploadAsset(Long paperId, int pageNo, String taskId, String attemptId,
                            Long ownerId, String pageAttemptId, String filename, byte[] bytes) {
    byte[] snapshot = bytes.clone();
    String digest = storage.sha256Hex(snapshot);
    String prefix = "papers/" + paperId + "/recognition/" + taskId + "/" + attemptId
        + "/" + pageAttemptId;
    String key = storage.generateStorageKey(filename, prefix, digest);
    long epoch = transactions.callRequiresNew(() -> {
      requireCurrent(paperId, pageNo, taskId, attemptId, ownerId, pageAttemptId);
      jdbc.update("INSERT INTO paper_recognition_object_candidates "
              + "(object_key, paper_id, recognition_task_id, recognition_attempt_id, owner_id, "
              + "page_no, page_attempt_id, sha256, content_length, verified, state, upload_epoch, lease_until, created_at) "
              + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE, 'PREPARING', 0, NULL, ?) "
              + "ON CONFLICT (object_key) DO NOTHING",
          key, paperId, taskId, attemptId, ownerId, pageNo, pageAttemptId, digest,
          snapshot.length, LocalDateTime.now());
      int claimed = jdbc.update("UPDATE paper_recognition_object_candidates SET state = 'UPLOADING', "
              + "upload_epoch = upload_epoch + 1, lease_until = ? "
              + "WHERE object_key = ? AND paper_id = ? AND recognition_task_id = ? "
              + "AND recognition_attempt_id = ? AND owner_id = ? AND page_no = ? "
              + "AND page_attempt_id = ? AND sha256 = ? AND content_length = ? "
              + "AND state IN ('PREPARING', 'UPLOADING') "
              + "AND (lease_until IS NULL OR lease_until < ?)",
          LocalDateTime.now().plusMinutes(10), key, paperId, taskId, attemptId, ownerId,
          pageNo, pageAttemptId, digest, snapshot.length, LocalDateTime.now());
      if (claimed != 1) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "识别素材候选正在由其他执行领取");
      }
      return jdbc.queryForObject("SELECT upload_epoch FROM paper_recognition_object_candidates WHERE object_key = ?",
          Long.class, key);
    });
    storage.uploadBytesAtKey(key, snapshot, "image/jpeg", digest);
    transactions.runRequiresNew(() -> {
      requireCurrent(paperId, pageNo, taskId, attemptId, ownerId, pageAttemptId);
      int updated = jdbc.update("UPDATE paper_recognition_object_candidates "
              + "SET verified = TRUE, state = 'UPLOADED', lease_until = NULL "
              + "WHERE object_key = ? AND paper_id = ? AND recognition_task_id = ? "
              + "AND recognition_attempt_id = ? AND owner_id = ? AND page_no = ? "
              + "AND page_attempt_id = ? AND sha256 = ? AND content_length = ? "
              + "AND state = 'UPLOADING' AND upload_epoch = ? AND lease_until > ?",
          key, paperId, taskId, attemptId, ownerId, pageNo, pageAttemptId, digest, snapshot.length,
          epoch, LocalDateTime.now());
      if (updated != 1) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "识别素材候选校验失败");
      }
    });
    return key;
  }

  private void requireCurrent(Long paperId, int pageNo, String taskId, String attemptId,
                              Long ownerId, String pageAttemptId) {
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
      throw new BusinessException(ErrorCode.BAD_REQUEST, "识别任务执行权已失效");
    }
  }
}
