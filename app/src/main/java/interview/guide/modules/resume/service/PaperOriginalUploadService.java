package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.resume.model.PaperInputFileEntity;
import interview.guide.modules.resume.repository.PaperInputFileRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class PaperOriginalUploadService {
  private final ResumeRepository papers;
  private final PaperInputFileRepository files;
  private final FileStorageService storage;
  private final JdbcTemplate jdbc;
  private final TransactionalExecutor transactions;

  record UploadPart(String filename, String contentType, byte[] bytes) {}
  record Candidate(String key, String digest, long length) {}
  record UploadBatch(Long paperId, String taskId, String attemptId, List<Candidate> candidates) {}

  public UploadBatch register(PracticePaperEntity paper, List<UploadPart> parts) {
    String taskId = UUID.randomUUID().toString();
    String attemptId = UUID.randomUUID().toString();
    return transactions.callRequiresNew(() -> {
      paper.setInputTaskId(taskId);
      paper.setInputUploadAttemptId(attemptId);
      paper.setInputUploadStatus("UPLOAD_PREPARING");
      PracticePaperEntity saved = papers.saveAndFlush(paper);
      List<Candidate> candidates = new ArrayList<>();
      List<PaperInputFileEntity> inputFiles = new ArrayList<>();
      int sequence = 0;
      for (UploadPart part : parts) {
        String digest = storage.sha256Hex(part.bytes());
        String prefix = "papers/" + saved.getId() + "/input/" + taskId + "/originals";
        String key = storage.generateStorageKey(part.filename(), prefix, digest);
        candidates.add(new Candidate(key, digest, part.bytes().length));
        PaperInputFileEntity file = new PaperInputFileEntity();
        file.setPaperId(saved.getId());
        file.setSeq(++sequence);
        file.setStorageKey(key);
        file.setFilename(part.filename());
        file.setContentType(part.contentType());
        file.setSizeBytes((long) part.bytes().length);
        inputFiles.add(file);
        jdbc.update("INSERT INTO paper_input_object_candidates "
                + "(object_key,paper_id,input_task_id,attempt_id,sha256,content_length,verified,created_at) "
                + "VALUES (?,?,?,?,?,?,FALSE,?)", key, saved.getId(), taskId, attemptId,
            digest, part.bytes().length, LocalDateTime.now());
      }
      files.saveAll(inputFiles);
      return new UploadBatch(saved.getId(), taskId, attemptId, List.copyOf(candidates));
    });
  }

  public UploadBatch takeOver(Long paperId, Long ownerId, List<UploadPart> parts) {
    String attemptId = UUID.randomUUID().toString();
    return transactions.callRequiresNew(() -> {
      PracticePaperEntity paper = papers.findByIdForUpdate(paperId)
          .orElseThrow(() -> new BusinessException(ErrorCode.PAPER_NOT_FOUND, "试卷不存在"));
      if (!Objects.equals(paper.getOwnerId(), ownerId) || paper.getInputTaskId() == null
          || !"UPLOAD_PREPARING".equals(paper.getInputUploadStatus())) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "原文件不可自动接管，请人工核对");
      }
      List<PaperInputFileEntity> inputFiles = files.findByPaperIdOrderBySeqAsc(paperId);
      if (inputFiles.size() != parts.size()) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "原文件数量不匹配");
      }
      List<Candidate> candidates = new ArrayList<>();
      for (int index = 0; index < parts.size(); index++) {
        UploadPart part = parts.get(index);
        String digest = storage.sha256Hex(part.bytes());
        String key = inputFiles.get(index).getStorageKey();
        int updated = jdbc.update("UPDATE paper_input_object_candidates SET attempt_id = ?, verified = FALSE "
                + "WHERE object_key = ? AND paper_id = ? AND input_task_id = ? "
                + "AND sha256 = ? AND content_length = ?", attemptId, key, paperId,
            paper.getInputTaskId(), digest, part.bytes().length);
        if (updated != 1) {
          throw new BusinessException(ErrorCode.BAD_REQUEST, "原文件内容不匹配，请人工核对");
        }
        candidates.add(new Candidate(key, digest, part.bytes().length));
      }
      paper.setInputUploadAttemptId(attemptId);
      paper.setInputUpdatedAt(LocalDateTime.now());
      papers.save(paper);
      return new UploadBatch(paperId, paper.getInputTaskId(), attemptId, List.copyOf(candidates));
    });
  }

  public void upload(UploadBatch batch, List<UploadPart> parts) {
    if (batch.candidates().size() != parts.size()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "原文件数量不匹配");
    }
    for (int index = 0; index < parts.size(); index++) {
      UploadPart part = parts.get(index);
      Candidate candidate = batch.candidates().get(index);
      storage.uploadBytesAtKey(candidate.key(), part.bytes(), part.contentType(), candidate.digest());
    }
    transactions.runRequiresNew(() -> {
      PracticePaperEntity paper = papers.findByIdForUpdate(batch.paperId())
          .orElseThrow(() -> new BusinessException(ErrorCode.PAPER_NOT_FOUND, "试卷不存在"));
      if (!Objects.equals(paper.getInputTaskId(), batch.taskId())
          || !Objects.equals(paper.getInputUploadAttemptId(), batch.attemptId())
          || !"UPLOAD_PREPARING".equals(paper.getInputUploadStatus())) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "原文件上传执行权已失效");
      }
      for (Candidate candidate : batch.candidates()) {
        int updated = jdbc.update("UPDATE paper_input_object_candidates SET verified = TRUE "
                + "WHERE object_key = ? AND paper_id = ? AND input_task_id = ? AND attempt_id = ? "
                + "AND sha256 = ? AND content_length = ?", candidate.key(), batch.paperId(),
            batch.taskId(), batch.attemptId(), candidate.digest(), candidate.length());
        if (updated != 1) {
          throw new BusinessException(ErrorCode.BAD_REQUEST, "原文件候选归属不匹配");
        }
      }
      paper.setInputUploadStatus("UPLOADED");
      paper.setInputStatus(AsyncTaskStatus.PENDING);
      paper.setInputError(null);
      paper.setInputUpdatedAt(LocalDateTime.now());
      papers.save(paper);
    });
  }

  public void verifyReady(Long paperId, String taskId, List<UploadPart> parts) {
    List<PaperInputFileEntity> inputFiles = files.findByPaperIdOrderBySeqAsc(paperId);
    if (inputFiles.size() != parts.size()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "原文件数量不匹配，请人工核对");
    }
    for (int index = 0; index < parts.size(); index++) {
      byte[] expected = parts.get(index).bytes();
      String key = inputFiles.get(index).getStorageKey();
      String digest = storage.sha256Hex(expected);
      Integer matches = jdbc.queryForObject("SELECT COUNT(*) FROM paper_input_object_candidates "
          + "WHERE object_key = ? AND paper_id = ? AND input_task_id = ? "
          + "AND sha256 = ? AND content_length = ? AND verified = TRUE",
          Integer.class, key, paperId, taskId, digest, expected.length);
      if (matches == null || matches != 1) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "已上传原文件归属不明，请人工核对");
      }
      byte[] actual = storage.downloadFile(key);
      if (actual.length != expected.length
          || !storage.sha256Hex(actual).equals(digest)) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "已上传原文件内容不匹配，请人工核对");
      }
    }
  }

  public boolean recoverUploaded(Long paperId, String taskId, String attemptId) {
    List<PaperInputFileEntity> inputFiles = files.findByPaperIdOrderBySeqAsc(paperId);
    List<Candidate> candidates = jdbc.query("SELECT object_key, sha256, content_length "
            + "FROM paper_input_object_candidates WHERE paper_id = ? AND input_task_id = ? AND attempt_id = ?",
        (row, number) -> new Candidate(row.getString(1), row.getString(2), row.getLong(3)),
        paperId, taskId, attemptId);
    if (inputFiles.isEmpty() || inputFiles.size() != candidates.size()
        || !candidates.stream().map(Candidate::key).collect(java.util.stream.Collectors.toSet())
            .containsAll(inputFiles.stream().map(PaperInputFileEntity::getStorageKey).toList())) {
      log.warn("原文件候选清单不完整，等待人工核对: paperId={}, taskId={}", paperId, taskId);
      markNeedsRetransmission(paperId, taskId, attemptId);
      return false;
    }
    try {
      for (Candidate candidate : candidates) {
        byte[] actual = storage.downloadFile(candidate.key());
        if (actual.length != candidate.length()
            || !candidate.digest().equals(storage.sha256Hex(actual))) {
          log.warn("原文件内容不匹配，等待重传: paperId={}, taskId={}", paperId, taskId);
          markNeedsRetransmission(paperId, taskId, attemptId);
          return false;
        }
      }
    } catch (BusinessException error) {
      log.warn("原文件尚不可用，等待重传: paperId={}, taskId={}", paperId, taskId);
      markNeedsRetransmission(paperId, taskId, attemptId);
      return false;
    }
    return transactions.callRequiresNew(() -> {
      PracticePaperEntity paper = papers.findByIdForUpdate(paperId).orElse(null);
      if (paper == null || !Objects.equals(paper.getInputTaskId(), taskId)
          || !Objects.equals(paper.getInputUploadAttemptId(), attemptId)
          || !"UPLOAD_PREPARING".equals(paper.getInputUploadStatus())) {
        return false;
      }
      for (Candidate candidate : candidates) {
        int updated = jdbc.update("UPDATE paper_input_object_candidates SET verified = TRUE "
            + "WHERE object_key = ? AND paper_id = ? AND input_task_id = ? AND attempt_id = ? "
            + "AND sha256 = ? AND content_length = ?", candidate.key(), paperId, taskId, attemptId,
            candidate.digest(), candidate.length());
        if (updated != 1) {
          throw new BusinessException(ErrorCode.BAD_REQUEST, "原文件候选归属不匹配");
        }
      }
      paper.setInputUploadStatus("UPLOADED");
      paper.setInputStatus(AsyncTaskStatus.PENDING);
      paper.setInputError(null);
      paper.setInputUpdatedAt(LocalDateTime.now());
      papers.save(paper);
      return true;
    });
  }

  private void markNeedsRetransmission(Long paperId, String taskId, String attemptId) {
    transactions.runRequiresNew(() -> {
      PracticePaperEntity paper = papers.findByIdForUpdate(paperId).orElse(null);
      if (paper != null && Objects.equals(paper.getInputTaskId(), taskId)
          && Objects.equals(paper.getInputUploadAttemptId(), attemptId)
          && "UPLOAD_PREPARING".equals(paper.getInputUploadStatus())) {
        paper.setInputStatus(AsyncTaskStatus.FAILED);
        paper.setInputError("原始文件尚未就绪，请使用相同文件重新上传");
        paper.setInputUpdatedAt(LocalDateTime.now());
        papers.save(paper);
      }
    });
  }
}
