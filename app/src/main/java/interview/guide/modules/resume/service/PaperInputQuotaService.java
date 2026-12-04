package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.sql.Date;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PaperInputQuotaService {
  private static final int DAILY_PAGE_QUOTA = 50;
  private final ResumeRepository papers;
  private final JdbcTemplate jdbc;

  @Transactional(rollbackFor = Exception.class)
  public void charge(Long paperId, String taskId, String attemptId, int pages) {
    PracticePaperEntity paper = papers.findByIdForUpdate(paperId)
        .orElseThrow(() -> new BusinessException(ErrorCode.PAPER_NOT_FOUND, "试卷不存在"));
    if (paper.getInputStatus() != AsyncTaskStatus.PROCESSING
        || !Objects.equals(paper.getInputTaskId(), taskId)
        || !Objects.equals(paper.getInputAttemptId(), attemptId)
        || paper.getInputBillingDate() == null || pages <= 0) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "输入任务已失效或计费信息不完整");
    }
    String ownerKey = paper.getOwnerId() == null ? "anonymous" : paper.getOwnerId().toString();
    Date billingDate = Date.valueOf(paper.getInputBillingDate());
    Date baselineDate = jdbc.query("SELECT baseline_date FROM input_quota_cutover "
        + "WHERE id = 1 AND active = TRUE FOR SHARE",
        result -> result.next() ? result.getDate(1) : null);
    if (baselineDate == null || billingDate.before(baselineDate)) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "上传额度基线尚未确认，请稍后重试");
    }
    jdbc.update("INSERT INTO input_quota_days (owner_key, billing_date, pages) VALUES (?, ?, 0) "
        + "ON CONFLICT (owner_key, billing_date) DO NOTHING", ownerKey, billingDate);
    Integer used = jdbc.queryForObject("SELECT pages FROM input_quota_days "
        + "WHERE owner_key = ? AND billing_date = ? FOR UPDATE", Integer.class, ownerKey, billingDate);
    Integer existing = jdbc.query("SELECT pages FROM input_quota_ledger WHERE input_task_id = ?",
        result -> result.next() ? result.getInt(1) : null, taskId);
    if (existing != null) {
      if (existing != pages) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "上传任务页数变化，需要人工核对");
      }
      return;
    }
    if (used == null || used + pages > DAILY_PAGE_QUOTA) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "今日识别页数已用完（上限 50 页/天）");
    }
    jdbc.update("INSERT INTO input_quota_ledger (input_task_id, owner_key, billing_date, pages) "
        + "VALUES (?, ?, ?, ?)", taskId, ownerKey, billingDate, pages);
    jdbc.update("UPDATE input_quota_days SET pages = pages + ? WHERE owner_key = ? AND billing_date = ?",
        pages, ownerKey, billingDate);
  }
}
