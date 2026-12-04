package interview.guide.modules.resume.service;

import static org.assertj.core.api.Assertions.assertThat;

import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.resume.model.AnalysisAvailability;
import interview.guide.modules.resume.model.PaperAnalysisEntity;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class PaperExtractionAvailabilityTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final PaperExtractionAvailability availability = new PaperExtractionAvailability(mapper);

  @Test
  @DisplayName("只认可当前任务及版本的完整会话和摘要")
  void requiresCurrentCompleteArtifact() {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setId(1L);
    paper.setOwnerId(42L);
    paper.setContentRevision(3);
    paper.setAnalysisStatus(AsyncTaskStatus.COMPLETED);
    paper.setAnalysisTaskId("task");
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setSessionId("session");
    session.setResumeId(1L);
    session.setOwnerId(42L);
    session.setSourceType("PAPER");
    session.setAnalysisTaskId("task");
    session.setPaperContentRevision(3L);
    session.setTotalQuestions(1);
    session.setPaperJson(PaperTree.fromFlatQuestions(List.of(
        InterviewQuestionDTO.create(0, "题目", "TEXT", "分类")), "试卷").toJson(mapper));
    PaperAnalysisEntity summary = new PaperAnalysisEntity();
    summary.setPracticeSessionId("session");
    summary.setQuestionCount(1);
    summary.setSummary("完整摘要");

    assertThat(availability.current(paper, List.of(session), List.of(summary))).contains(session);
    session.setAnalysisTaskId("old-task");
    assertThat(availability.current(paper, List.of(session), List.of(summary))).isEmpty();
    session.setAnalysisTaskId("task");
    summary.setQuestionCount(2);
    assertThat(availability.current(paper, List.of(session), List.of(summary))).isEmpty();
  }

  @Test
  @DisplayName("历史已完成试卷核对全部通过：复用原会话，不回填任务身份")
  void legacyPaperReusesVerifiedSession() {
    LegacyFixture fixture = legacyFixture();

    PaperExtractionAvailability.ReviewOutcome outcome =
        availability.review(fixture.paper(), List.of(fixture.session()), List.of(fixture.summary()));

    assertThat(outcome.availability()).isEqualTo(AnalysisAvailability.LEGACY_UNVERIFIED);
    assertThat(outcome.manualReviewReason()).isNull();
    assertThat(outcome.session()).isSameAs(fixture.session());
    // 核对是只读的：不给会话/试卷回填任何切题任务身份
    assertThat(fixture.session().getAnalysisTaskId()).isNull();
    assertThat(fixture.paper().getAnalysisTaskId()).isNull();
  }

  @Test
  @DisplayName("历史已完成试卷零个或两个无任务会话都要人工核对")
  void legacyPaperRequiresManualReviewWhenSessionCountIsNotOne() {
    LegacyFixture fixture = legacyFixture();

    assertThat(availability.review(fixture.paper(), List.of(), List.of(fixture.summary())).availability())
        .isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
    assertThat(availability.review(fixture.paper(), List.of(), List.of(fixture.summary())).manualReviewReason())
        .isEqualTo(PaperExtractionAvailability.LEGACY_MANUAL_REVIEW_MESSAGE);

    PracticeSessionEntity second = new PracticeSessionEntity();
    second.setSessionId("session-2");
    second.setResumeId(1L);
    second.setOwnerId(42L);
    second.setSourceType("PAPER");
    second.setPaperContentRevision(3L);
    second.setTotalQuestions(1);
    second.setPaperJson(fixture.session().getPaperJson());

    assertThat(availability.review(fixture.paper(), List.of(fixture.session(), second),
        List.of(fixture.summary())).availability())
        .isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
  }

  @Test
  @DisplayName("历史已完成试卷缺摘要、题数或题目树不符都要人工核对")
  void legacyPaperRequiresManualReviewWhenArtifactIncomplete() {
    LegacyFixture fixture = legacyFixture();

    fixture.summary().setSummary(" ");
    assertThat(availability.review(fixture.paper(), List.of(fixture.session()), List.of(fixture.summary()))
        .availability()).isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);

    fixture.summary().setSummary("完整摘要");
    fixture.summary().setQuestionCount(2);
    assertThat(availability.review(fixture.paper(), List.of(fixture.session()), List.of(fixture.summary()))
        .availability()).isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);

    fixture.summary().setQuestionCount(1);
    fixture.session().setPaperJson(PaperTree.fromFlatQuestions(List.of(
        InterviewQuestionDTO.create(0, "题目一", "TEXT", "分类"),
        InterviewQuestionDTO.create(1, "题目二", "TEXT", "分类")), "试卷").toJson(mapper));
    assertThat(availability.review(fixture.paper(), List.of(fixture.session()), List.of(fixture.summary()))
        .availability()).isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
  }

  @Test
  @DisplayName("当前任务试卷核对失败不附加历史核对提示")
  void currentPaperFailureKeepsNoLegacyReason() {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setId(1L);
    paper.setOwnerId(42L);
    paper.setContentRevision(3);
    paper.setAnalysisStatus(AsyncTaskStatus.COMPLETED);
    paper.setAnalysisTaskId("task");

    PaperExtractionAvailability.ReviewOutcome outcome = availability.review(paper, List.of(), List.of());

    assertThat(outcome.availability()).isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
    assertThat(outcome.manualReviewReason()).isNull();
  }

  @Test
  @DisplayName("legacy 会话来源不是 PAPER 时也要人工核对")
  void legacyPaperRequiresManualReviewWhenSessionIsNotPaper() {
    LegacyFixture fixture = legacyFixture();
    fixture.session().setSourceType("NORMAL");

    PaperExtractionAvailability.ReviewOutcome outcome =
        availability.review(fixture.paper(), List.of(fixture.session()), List.of(fixture.summary()));

    assertThat(outcome.availability()).isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
    assertThat(outcome.manualReviewReason())
        .isEqualTo(PaperExtractionAvailability.LEGACY_MANUAL_REVIEW_MESSAGE);
  }

  @Test
  @DisplayName("legacy 题目树无法解析时也要人工核对")
  void legacyPaperRequiresManualReviewWhenPaperJsonUnparseable() {
    LegacyFixture fixture = legacyFixture();
    fixture.session().setPaperJson("{ broken");

    assertThat(availability.review(fixture.paper(), List.of(fixture.session()), List.of(fixture.summary()))
        .availability()).isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
  }

  @Test
  @DisplayName("legacy 题目索引越界时也要人工核对")
  void legacyPaperRequiresManualReviewWhenQuestionIndexOutOfRange() {
    LegacyFixture fixture = legacyFixture();
    fixture.session().setPaperJson(PaperTree.fromFlatQuestions(List.of(
        InterviewQuestionDTO.create(0, "题目一", "TEXT", "分类"),
        InterviewQuestionDTO.create(1, "题目二", "TEXT", "分类")), "试卷").toJson(mapper));
    // 会话题数仍为 1，与题目树 2 题不符 → 人工核对
    assertThat(availability.review(fixture.paper(), List.of(fixture.session()), List.of(fixture.summary()))
        .availability()).isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
  }

  private LegacyFixture legacyFixture() {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setId(1L);
    paper.setOwnerId(42L);
    paper.setContentRevision(3);
    paper.setAnalysisStatus(AsyncTaskStatus.COMPLETED);
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setSessionId("session");
    session.setResumeId(1L);
    session.setOwnerId(42L);
    session.setSourceType("PAPER");
    session.setPaperContentRevision(3L);
    session.setTotalQuestions(1);
    session.setPaperJson(PaperTree.fromFlatQuestions(List.of(
        InterviewQuestionDTO.create(0, "题目", "TEXT", "分类")), "试卷").toJson(mapper));
    PaperAnalysisEntity summary = new PaperAnalysisEntity();
    summary.setPracticeSessionId("session");
    summary.setQuestionCount(1);
    summary.setSummary("完整摘要");
    return new LegacyFixture(paper, session, summary);
  }

  private record LegacyFixture(PracticePaperEntity paper, PracticeSessionEntity session,
      PaperAnalysisEntity summary) {
  }
}
