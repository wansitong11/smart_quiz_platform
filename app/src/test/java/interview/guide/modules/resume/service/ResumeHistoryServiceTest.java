package interview.guide.modules.resume.service;

import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.infrastructure.export.PdfExportService;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.practice.service.InterviewPersistenceService;
import interview.guide.modules.resume.mapper.ResumeMapper;
import interview.guide.modules.resume.model.AnalysisAvailability;
import interview.guide.modules.resume.model.PaperAnalysisEntity;
import interview.guide.modules.resume.model.ResumeDetailDTO;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("试卷详情可用性与人工核对契约")
class ResumeHistoryServiceTest {

  private static final long PAPER_ID = 7L;
  private static final long OWNER_ID = 42L;
  private static final long REVISION = 3L;

  @Mock
  private ResumePersistenceService resumePersistenceService;
  @Mock
  private InterviewPersistenceService interviewPersistenceService;
  @Mock
  private PdfExportService pdfExportService;
  @Mock
  private OwnerScope ownerScope;

  private final ObjectMapper mapper = new ObjectMapper();
  private final ResumeMapper resumeMapper = Mappers.getMapper(ResumeMapper.class);
  private ResumeHistoryService historyService;

  @BeforeEach
  void setUp() {
    historyService = new ResumeHistoryService(
        resumePersistenceService,
        interviewPersistenceService,
        pdfExportService,
        mapper,
        resumeMapper,
        ownerScope,
        new PaperExtractionAvailability(mapper));
    when(ownerScope.currentUserId()).thenReturn(OWNER_ID);
    lenient().when(resumePersistenceService.toAnalysisHistoryDTO(any()))
        .thenAnswer(invocation -> {
          PaperAnalysisEntity entity = invocation.getArgument(0);
          return new ResumeDetailDTO.AnalysisHistoryDTO(
              entity.getId(), entity.getQuestionCount(), entity.getTotalScore(),
              entity.getSummary(), entity.getAnalyzedAt(), entity.getPracticeSessionId(),
              List.of(), List.of());
        });
  }

  @Test
  @DisplayName("legacy 未答或进行中唯一会话保持 LEGACY_UNVERIFIED 且允许开始作答")
  void legacyUnfinishedSessionAllowsStart() {
    for (PracticeSessionEntity.SessionStatus status : List.of(
        PracticeSessionEntity.SessionStatus.CREATED,
        PracticeSessionEntity.SessionStatus.IN_PROGRESS)) {
      PracticePaperEntity paper = paper(null);
      PracticeSessionEntity session = session("s1", status, null);
      PaperAnalysisEntity analysis = analysis("s1", "完整摘要");
      stubPaperDetail(paper, List.of(session), List.of(analysis),
          status == PracticeSessionEntity.SessionStatus.IN_PROGRESS ? Set.of("s1") : Set.of());

      ResumeDetailDTO detail = historyService.getResumeDetail(PAPER_ID);

      assertThat(detail.analysisAvailability()).isEqualTo(AnalysisAvailability.LEGACY_UNVERIFIED);
      assertThat(detail.currentAnalysisSessionId()).isEqualTo("s1");
      assertThat(detail.manualReviewReason()).isNull();
      assertThat(detail.canStartPractice()).isTrue();
    }
  }

  @Test
  @DisplayName("legacy 已交卷 COMPLETED/EVALUATED 保留摘要并置 canStartPractice=false")
  void legacyCompletedOrEvaluatedDisablesStartWhilePreservingSummary() {
    for (PracticeSessionEntity.SessionStatus status : List.of(
        PracticeSessionEntity.SessionStatus.COMPLETED,
        PracticeSessionEntity.SessionStatus.EVALUATED)) {
      PracticePaperEntity paper = paper(null);
      PracticeSessionEntity session = session("s1", status, null);
      PaperAnalysisEntity analysis = analysis("s1", "完整摘要");
      stubPaperDetail(paper, List.of(session), List.of(analysis), Set.of("s1"));

      ResumeDetailDTO detail = historyService.getResumeDetail(PAPER_ID);

      assertThat(detail.analysisAvailability()).isEqualTo(AnalysisAvailability.LEGACY_UNVERIFIED);
      assertThat(detail.currentAnalysisSessionId()).isEqualTo("s1");
      assertThat(detail.manualReviewReason()).isNull();
      assertThat(detail.canStartPractice()).isFalse();
    }
  }

  @Test
  @DisplayName("legacy 人工核对无已答草稿时 currentAnalysisSessionId=null 且禁止开始")
  void legacyManualReviewWithoutDraftDisablesStart() {
    PracticePaperEntity paper = paper(null);
    PracticeSessionEntity s1 = session("s1", PracticeSessionEntity.SessionStatus.CREATED, null);
    PracticeSessionEntity s2 = session("s2", PracticeSessionEntity.SessionStatus.CREATED, null);
    stubPaperDetail(paper, List.of(s1, s2), List.of(analysis("s1", "摘要")), Set.of());

    ResumeDetailDTO detail = historyService.getResumeDetail(PAPER_ID);

    assertThat(detail.analysisAvailability()).isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
    assertThat(detail.currentAnalysisSessionId()).isNull();
    assertThat(detail.manualReviewReason())
        .isEqualTo(PaperExtractionAvailability.LEGACY_MANUAL_REVIEW_MESSAGE);
    assertThat(detail.canStartPractice()).isFalse();
  }

  @Test
  @DisplayName("legacy 人工核对但存在同版本已答草稿时：currentAnalysisSessionId 仍为 null，canStartPractice 为 true")
  void legacyManualReviewWithAnsweredDraftAllowsResuming() {
    PracticePaperEntity paper = paper(null);
    PracticeSessionEntity s1 = session("s1", PracticeSessionEntity.SessionStatus.IN_PROGRESS, null);
    PracticeSessionEntity s2 = session("s2", PracticeSessionEntity.SessionStatus.CREATED, null);
    stubPaperDetail(paper, List.of(s1, s2), List.of(analysis("s1", "摘要")), Set.of("s1"));

    ResumeDetailDTO detail = historyService.getResumeDetail(PAPER_ID);

    assertThat(detail.analysisAvailability()).isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
    assertThat(detail.currentAnalysisSessionId()).isNull();
    assertThat(detail.manualReviewReason())
        .isEqualTo(PaperExtractionAvailability.LEGACY_MANUAL_REVIEW_MESSAGE);
    assertThat(detail.canStartPractice()).isTrue();
  }

  @Test
  @DisplayName("当前任务试卷已交卷时保持 AVAILABLE 且允许再练")
  void currentTaskCompletedPaperStillAllowsRetry() {
    PracticePaperEntity paper = paper("task-1");
    PracticeSessionEntity session = session("s1", PracticeSessionEntity.SessionStatus.EVALUATED, "task-1");
    PaperAnalysisEntity analysis = analysis("s1", "完整摘要");
    stubPaperDetail(paper, List.of(session), List.of(analysis), Set.of("s1"));

    ResumeDetailDTO detail = historyService.getResumeDetail(PAPER_ID);

    assertThat(detail.analysisAvailability()).isEqualTo(AnalysisAvailability.AVAILABLE);
    assertThat(detail.currentAnalysisSessionId()).isEqualTo("s1");
    assertThat(detail.manualReviewReason()).isNull();
    assertThat(detail.canStartPractice()).isTrue();
  }

  @Test
  @DisplayName("当前任务缺摘要人工核对但有同版本已答草稿时：manualReviewReason=null 且允许续答")
  void currentTaskManualReviewWithAnsweredDraftAllowsResuming() {
    PracticePaperEntity paper = paper("task-1");
    PracticeSessionEntity session = session("s1", PracticeSessionEntity.SessionStatus.CREATED, "task-1");
    stubPaperDetail(paper, List.of(session), List.of(), Set.of("s1"));

    ResumeDetailDTO detail = historyService.getResumeDetail(PAPER_ID);

    assertThat(detail.analysisAvailability()).isEqualTo(AnalysisAvailability.MANUAL_REVIEW_REQUIRED);
    assertThat(detail.currentAnalysisSessionId()).isNull();
    assertThat(detail.manualReviewReason()).isNull();
    assertThat(detail.canStartPractice()).isTrue();
  }

  private void stubPaperDetail(PracticePaperEntity paper, List<PracticeSessionEntity> sessions,
      List<PaperAnalysisEntity> analyses, Set<String> answered) {
    when(resumePersistenceService.findById(PAPER_ID)).thenReturn(Optional.of(paper));
    when(resumePersistenceService.findAnalysesByResumeId(PAPER_ID)).thenReturn(analyses);
    when(interviewPersistenceService.findByResumeId(PAPER_ID)).thenReturn(sessions);
    when(interviewPersistenceService.findPaperSessionIdsWithAnswers(PAPER_ID)).thenReturn(answered);
  }

  private PracticePaperEntity paper(String analysisTaskId) {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setId(PAPER_ID);
    paper.setOwnerId(OWNER_ID);
    paper.setOriginalFilename("paper.pdf");
    paper.setFileSize(1024L);
    paper.setContentType("application/pdf");
    paper.setUploadedAt(LocalDateTime.now());
    paper.setInputStatus(AsyncTaskStatus.COMPLETED);
    paper.setRecognitionStatus(RecognitionStatus.NONE);
    paper.setAnalysisStatus(AsyncTaskStatus.COMPLETED);
    paper.setAnalysisTaskId(analysisTaskId);
    paper.setContentRevision(REVISION);
    return paper;
  }

  private PracticeSessionEntity session(String sessionId, PracticeSessionEntity.SessionStatus status,
      String analysisTaskId) {
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setSessionId(sessionId);
    session.setResumeId(PAPER_ID);
    session.setOwnerId(OWNER_ID);
    session.setSourceType("PAPER");
    session.setStatus(status);
    session.setAnalysisTaskId(analysisTaskId);
    session.setPaperContentRevision(REVISION);
    session.setTotalQuestions(1);
    session.setPaperJson(PaperTree.fromFlatQuestions(
        List.of(InterviewQuestionDTO.create(0, "题目", "SHORT_ANSWER", "分类")), "试卷").toJson(mapper));
    session.setCreatedAt(LocalDateTime.now());
    return session;
  }

  private PaperAnalysisEntity analysis(String sessionId, String summary) {
    PaperAnalysisEntity analysis = new PaperAnalysisEntity();
    analysis.setId(1L);
    analysis.setPracticeSessionId(sessionId);
    analysis.setQuestionCount(1);
    analysis.setTotalScore(10);
    analysis.setSummary(summary);
    analysis.setAnalyzedAt(LocalDateTime.now());
    return analysis;
  }
}
