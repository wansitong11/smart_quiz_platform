package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.resume.model.PaperPageEntity;
import interview.guide.modules.resume.model.PageStatus;
import interview.guide.modules.resume.model.PageSource;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import interview.guide.modules.resume.repository.PaperPageRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PaperInputPublishService {
  private final ResumeRepository papers;
  private final PaperPageRepository pages;
  private final PaperAssetRepository assets;
  private final PageTextMerger merger;
  private final JdbcTemplate jdbc;

  @Transactional(rollbackFor = Exception.class)
  public void publish(Long paperId, String taskId, String attemptId, String sourceType,
                      boolean vision, PaperRecognitionService.PreparedInputPages prepared) {
    PracticePaperEntity paper = papers.findByIdForUpdate(paperId)
        .orElseThrow(() -> new BusinessException(ErrorCode.PAPER_NOT_FOUND, "试卷不存在"));
    if (paper.getInputStatus() != AsyncTaskStatus.PROCESSING
        || !Objects.equals(paper.getInputTaskId(), taskId)
        || !Objects.equals(paper.getInputAttemptId(), attemptId)) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "输入任务执行权已失效");
    }
    if (vision && paper.getOwnerId() == null) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "识别任务缺少归属人，需要人工核对");
    }
    if (prepared == null || prepared.pages().isEmpty() || pages.countByPaperId(paperId) != 0) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "页面已存在或解析结果为空，请人工核对");
    }
    List<PaperPageEntity> preparedPages = prepared.pages();
    if (preparedPages.stream().anyMatch(page -> page.getPaperId() == null
        || !paperId.equals(page.getPaperId()) || page.getPageNo() <= 0
        || (page.getSource() == PageSource.IMAGE
            && (page.getImageKey() == null || page.getImageKey().isBlank())))
        || preparedPages.stream().map(PaperPageEntity::getPageNo).distinct().count() != preparedPages.size()
        || preparedPages.stream().mapToInt(PaperPageEntity::getPageNo).max().orElse(0) != preparedPages.size()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "输入页面不完整，请重新上传");
    }
    Set<String> objectKeys = Stream.concat(
        preparedPages.stream().map(PaperPageEntity::getImageKey),
        prepared.assets().stream().map(asset -> asset.getStorageKey()))
        .filter(Objects::nonNull).collect(Collectors.toSet());
    List<String> verifiedKeys = jdbc.queryForList(
        "SELECT object_key FROM paper_input_object_candidates WHERE paper_id = ? "
            + "AND input_task_id = ? AND attempt_id = ? AND verified = TRUE",
        String.class, paperId, taskId, attemptId);
    if (!verifiedKeys.containsAll(objectKeys)) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "输入对象未完成校验，请重新上传");
    }
    String text = null;
    if (!vision) {
      text = merger.mergePlain(preparedPages.stream()
          .filter(page -> page.getStatus() == PageStatus.READY).toList()).text();
      if (text == null || text.isBlank()) {
        throw new BusinessException(ErrorCode.PAPER_PARSE_FAILED, "无法从文件中提取文本内容");
      }
    }
    assets.saveAll(prepared.assets());
    pages.saveAll(preparedPages);
    LocalDateTime now = LocalDateTime.now();
    paper.setSourceType(sourceType);
    paper.setPageCount(preparedPages.size());
    paper.setInputStatus(AsyncTaskStatus.COMPLETED);
    paper.setInputAttemptId(null);
    paper.setInputUpdatedAt(now);
    paper.setRecognitionStatus(vision ? RecognitionStatus.PENDING : RecognitionStatus.NONE);
    paper.setRecognitionUpdatedAt(now);
    if (vision) {
      paper.setRecognitionTaskId(UUID.randomUUID().toString());
      paper.setRecognitionTaskOwnerId(paper.getOwnerId());
    }
    if (!vision) {
      paper.setResumeText(text);
      paper.setAnalysisTaskId(taskId);
      paper.setAnalysisStatus(AsyncTaskStatus.PENDING);
      paper.setAnalysisUpdatedAt(now);
    }
    papers.save(paper);
    jdbc.update("INSERT INTO paper_input_routes (input_task_id, paper_id, downstream_type, created_at) "
        + "VALUES (?, ?, ?, ?)", taskId, paperId, vision ? "RECOGNITION" : "EXTRACTION", now);
  }
}
