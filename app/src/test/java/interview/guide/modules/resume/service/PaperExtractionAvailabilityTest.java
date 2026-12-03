package interview.guide.modules.resume.service;

import static org.assertj.core.api.Assertions.assertThat;

import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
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
}
