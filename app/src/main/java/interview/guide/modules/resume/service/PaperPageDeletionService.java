package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.resume.model.PageStatus;
import interview.guide.modules.resume.repository.PaperPageRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.time.LocalDateTime;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PaperPageDeletionService {
  private final ResumeRepository papers;
  private final PaperPageRepository pages;
  private final JdbcTemplate jdbc;
  private final PaperContentGuard contentGuard;

  @Transactional(rollbackFor = Exception.class)
  public DeletionResult delete(Long paperId, int pageNo, Long ownerId) {
    var paper = papers.findByIdForUpdate(paperId)
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    if (ownerId == null || !Objects.equals(ownerId, paper.getOwnerId())) {
      throw new BusinessException(ErrorCode.NOT_FOUND);
    }
    if (paper.getRecognitionStatus() == RecognitionStatus.PENDING
        || paper.getRecognitionStatus() == RecognitionStatus.PROCESSING
        || paper.getRecognitionStatus() == RecognitionStatus.EXTRACTING) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "识别任务进行中，暂不能删除页面");
    }
    contentGuard.prepareForContentChange(paperId);
    var page = pages.findByPaperIdAndPageNo(paperId, pageNo)
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "页面不存在"));
    if (pages.countByPaperId(paperId) <= 1) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "至少要保留 1 页");
    }
    jdbc.update("UPDATE paper_assets SET page_no = NULL, page_id = NULL, "
            + "status = 'ORPHANED', orphan_reason = 'PAGE_DELETED' "
            + "WHERE paper_id = ? AND page_no = ?", paperId, pageNo);
    jdbc.update("UPDATE paper_recognition_object_candidates SET page_no = NULL, "
            + "state = 'ORPHANED', orphan_reason = 'PAGE_DELETED' "
            + "WHERE paper_id = ? AND page_no = ?", paperId, pageNo);
    pages.delete(page);
    pages.flush();
    pages.shiftPageNumbersUp(paperId, pageNo);
    jdbc.update("UPDATE paper_assets SET page_no = -page_no WHERE paper_id = ? AND page_no > ?",
        paperId, pageNo);
    jdbc.update("UPDATE paper_recognition_object_candidates SET page_no = -page_no "
        + "WHERE paper_id = ? AND page_no > ?", paperId, pageNo);
    pages.restoreShiftedPageNumbers(paperId);
    jdbc.update("UPDATE paper_assets SET page_no = -page_no - 1 WHERE paper_id = ? AND page_no < 0",
        paperId);
    jdbc.update("UPDATE paper_recognition_object_candidates SET page_no = -page_no - 1 "
        + "WHERE paper_id = ? AND page_no < 0", paperId);
    paper.setPageCount((int) pages.countByPaperId(paperId));
    LocalDateTime now = LocalDateTime.now();
    paper.setRecognitionUpdatedAt(now);
    var remaining = pages.findByPaperIdOrderByPageNoAsc(paperId);
    boolean unfinished = remaining.stream().anyMatch(remainingPage ->
        remainingPage.getStatus() == PageStatus.FAILED || remainingPage.getStatus() == PageStatus.PENDING);
    if (!unfinished && paper.getRecognitionStatus() == RecognitionStatus.FAILED) {
      paper.setRecognitionStatus(RecognitionStatus.NEEDS_REVIEW);
      paper.setRecognitionError(null);
    }
    papers.save(paper);
    papers.incrementContentRevision(paperId, now);
    return new DeletionResult(page.getImageKey(), paper.getPageCount());
  }

  public record DeletionResult(String imageKey, int pageCount) {
  }
}
