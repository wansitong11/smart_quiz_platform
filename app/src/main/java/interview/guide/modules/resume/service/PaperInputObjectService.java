package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.time.LocalDateTime;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class PaperInputObjectService {
  private final FileStorageService storage;
  private final ResumeRepository papers;
  private final JdbcTemplate jdbc;
  private final TransactionalExecutor transactions;

  public String uploadPage(Long paperId, int pageNo, String taskId, String attemptId, byte[] bytes) {
    byte[] snapshot = bytes.clone();
    String digest = storage.sha256Hex(snapshot);
    String key = storage.pageImageKey(paperId, pageNo, taskId, attemptId, digest);
    register(paperId, taskId, attemptId, key, digest, snapshot.length);
    storage.uploadPageImageAtKey(key, snapshot, digest);
    verify(paperId, taskId, attemptId, key, digest, snapshot.length);
    return key;
  }

  public String uploadAsset(Long paperId, String filename, String taskId, String attemptId, byte[] bytes) {
    byte[] snapshot = bytes.clone();
    String digest = storage.sha256Hex(snapshot);
    String prefix = "papers/" + paperId + "/input/" + taskId + "/" + attemptId + "/assets";
    String key = storage.generateStorageKey(filename, prefix, digest);
    register(paperId, taskId, attemptId, key, digest, snapshot.length);
    storage.uploadBytesAtKey(key, snapshot, "image/jpeg", digest);
    verify(paperId, taskId, attemptId, key, digest, snapshot.length);
    return key;
  }

  private void register(Long paperId, String taskId, String attemptId, String key, String digest, long length) {
    transactions.runRequiresNew(() -> {
      requireCurrent(paperId, taskId, attemptId);
      jdbc.update("INSERT INTO paper_input_object_candidates "
              + "(object_key, paper_id, input_task_id, attempt_id, sha256, content_length, verified, created_at) "
              + "VALUES (?, ?, ?, ?, ?, ?, FALSE, ?) ON CONFLICT (object_key) DO NOTHING",
          key, paperId, taskId, attemptId, digest, length, LocalDateTime.now());
      if (!matches(paperId, taskId, attemptId, key, digest, length, false)) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "对象候选归属不匹配");
      }
    });
  }

  private void verify(Long paperId, String taskId, String attemptId, String key, String digest, long length) {
    transactions.runRequiresNew(() -> {
      requireCurrent(paperId, taskId, attemptId);
      int updated = jdbc.update("UPDATE paper_input_object_candidates SET verified = TRUE "
              + "WHERE object_key = ? AND paper_id = ? AND input_task_id = ? AND attempt_id = ? "
              + "AND sha256 = ? AND content_length = ?",
          key, paperId, taskId, attemptId, digest, length);
      if (updated != 1) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "对象候选校验失败");
      }
    });
  }

  private boolean matches(Long paperId, String taskId, String attemptId, String key,
                          String digest, long length, boolean verified) {
    Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM paper_input_object_candidates "
            + "WHERE object_key = ? AND paper_id = ? AND input_task_id = ? AND attempt_id = ? "
            + "AND sha256 = ? AND content_length = ? AND (verified = TRUE OR ? = FALSE)",
        Integer.class, key, paperId, taskId, attemptId, digest, length, verified);
    return count != null && count == 1;
  }

  private void requireCurrent(Long paperId, String taskId, String attemptId) {
    var paper = papers.findByIdForUpdate(paperId)
        .orElseThrow(() -> new BusinessException(ErrorCode.PAPER_NOT_FOUND, "试卷不存在"));
    if (paper.getInputStatus() != AsyncTaskStatus.PROCESSING
        || !Objects.equals(paper.getInputTaskId(), taskId)
        || !Objects.equals(paper.getInputAttemptId(), attemptId)) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "输入任务执行权已失效");
    }
  }
}
