package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.resume.model.AnalysisAvailability;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.resume.model.PaperAnalysisEntity;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class PaperExtractionAvailability {
  private final ObjectMapper objectMapper;

  /** 历史已完成试卷（analysis_task_id 为空）切题记录未通过自动核对时的统一提示。 */
  public static final String LEGACY_MANUAL_REVIEW_MESSAGE =
      "该历史试卷的切题记录需要人工核对，系统不会自动重跑";

  /**
   * 核对结论。{@code session} 在 {@link AnalysisAvailability#AVAILABLE} 与
   * {@link AnalysisAvailability#LEGACY_UNVERIFIED} 下为通过核对的会话，其余为 null；
   * {@code manualReviewReason} 仅在历史试卷核对不通过时非空（固定提示人工核对且不自动重跑）；
   * {@code paperContentRevision} 为会话冻结的试卷版本，供开始作答入口与当前版本比对。
   */
  public record ReviewOutcome(AnalysisAvailability availability, String manualReviewReason,
      PracticeSessionEntity session, Long paperContentRevision) {
    static ReviewOutcome usable(AnalysisAvailability availability, PracticeSessionEntity session) {
      return new ReviewOutcome(availability, null, session,
          session == null ? null : session.getPaperContentRevision());
    }

    static ReviewOutcome manualReview() {
      return new ReviewOutcome(AnalysisAvailability.MANUAL_REVIEW_REQUIRED, null, null, null);
    }

    /** 历史已完成试卷核对不通过：提示人工核对，系统不会自动重跑。 */
    static ReviewOutcome legacyManualReview() {
      return new ReviewOutcome(AnalysisAvailability.MANUAL_REVIEW_REQUIRED,
          LEGACY_MANUAL_REVIEW_MESSAGE, null, null);
    }
  }

  /** 当前可作答的会话：当前任务或核对通过的历史试卷都返回；不可用时为空。 */
  public Optional<PracticeSessionEntity> current(PracticePaperEntity paper,
      List<PracticeSessionEntity> sessions, List<PaperAnalysisEntity> analyses) {
    ReviewOutcome outcome = review(paper, sessions, analyses);
    return outcome.session() == null ? Optional.empty() : Optional.of(outcome.session());
  }

  /**
   * 只读核对结论，供详情页透出人工核对提示。
   * <p>
   * 判定不回填、不重切：
   * <ul>
   *   <li>有切题任务身份的试卷：命中当前任务且核对通过 → {@code AVAILABLE}；</li>
   *   <li>历史已完成试卷（无切题任务身份）：恰好命中一条无任务会话且核对全部通过 →
   *       {@code LEGACY_UNVERIFIED}，可复用原有会话作答并看摘要；</li>
   *   <li>其余一律 {@code MANUAL_REVIEW_REQUIRED}，附大白话原因。</li>
   * </ul>
   */
  public ReviewOutcome review(PracticePaperEntity paper,
      List<PracticeSessionEntity> sessions, List<PaperAnalysisEntity> analyses) {
    if (paper == null || paper.getAnalysisStatus() != AsyncTaskStatus.COMPLETED
        || paper.getOwnerId() == null) {
      return paper != null && paper.getAnalysisTaskId() == null
          ? ReviewOutcome.legacyManualReview()
          : ReviewOutcome.manualReview();
    }
    boolean legacy = paper.getAnalysisTaskId() == null;
    // legacy 只在 PAPER 会话里找“无任务身份”的那一条（避免无关 NORMAL 会话撑大计数）；
    // 当前任务命中“等于该任务”的会话。两者都要求恰好一条。
    List<PracticeSessionEntity> matching = sessions.stream()
        .filter(session -> legacy
            ? "PAPER".equals(session.getSourceType()) && session.getAnalysisTaskId() == null
            : Objects.equals(session.getAnalysisTaskId(), paper.getAnalysisTaskId()))
        .toList();
    if (matching.size() != 1) {
      return legacy
          ? ReviewOutcome.legacyManualReview()
          : ReviewOutcome.manualReview();
    }
    PracticeSessionEntity session = matching.get(0);
    if (!sessionUsable(paper, session, analyses)) {
      return legacy
          ? ReviewOutcome.legacyManualReview()
          : ReviewOutcome.manualReview();
    }
    return ReviewOutcome.usable(
        legacy ? AnalysisAvailability.LEGACY_UNVERIFIED : AnalysisAvailability.AVAILABLE, session);
  }

  /** 会话归属/版本/题数、摘要与题目树是否全部核对通过。 */
  private boolean sessionUsable(PracticePaperEntity paper, PracticeSessionEntity session,
      List<PaperAnalysisEntity> analyses) {
    if (!"PAPER".equals(session.getSourceType()) || !Objects.equals(session.getResumeId(), paper.getId())
        || !Objects.equals(session.getOwnerId(), paper.getOwnerId())
        || !Objects.equals(session.getPaperContentRevision(), paper.getContentRevision())
        || session.getTotalQuestions() == null || session.getTotalQuestions() <= 0) {
      return false;
    }
    List<PaperAnalysisEntity> summaries = analyses.stream()
        .filter(analysis -> Objects.equals(analysis.getPracticeSessionId(), session.getSessionId()))
        .toList();
    if (summaries.size() != 1 || summaries.get(0).getSummary() == null
        || summaries.get(0).getSummary().isBlank()
        || !Objects.equals(summaries.get(0).getQuestionCount(), session.getTotalQuestions())) {
      return false;
    }
    // 题目树可解析、题数与会话一致、索引合法且不重复、无空题。
    try {
      var questions = PaperTree.parse(objectMapper, session.getPaperJson()).flattenQuestions();
      if (questions.size() != session.getTotalQuestions()
          || questions.stream().anyMatch(question -> question.question() == null
              || question.question().isBlank()
              || question.questionIndex() < 0
              || question.questionIndex() >= session.getTotalQuestions())
          || questions.stream().map(question -> question.questionIndex()).distinct().count() != questions.size()) {
        return false;
      }
      return true;
    } catch (BusinessException error) {
      return false;
    }
  }
}
