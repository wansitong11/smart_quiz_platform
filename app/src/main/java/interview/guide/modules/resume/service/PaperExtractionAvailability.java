package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.model.AsyncTaskStatus;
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

  public Optional<PracticeSessionEntity> current(PracticePaperEntity paper,
      List<PracticeSessionEntity> sessions, List<PaperAnalysisEntity> analyses) {
    if (paper.getAnalysisStatus() != AsyncTaskStatus.COMPLETED || paper.getAnalysisTaskId() == null
        || paper.getOwnerId() == null) {
      return Optional.empty();
    }
    List<PracticeSessionEntity> matching = sessions.stream()
        .filter(session -> Objects.equals(session.getAnalysisTaskId(), paper.getAnalysisTaskId()))
        .toList();
    if (matching.size() != 1) {
      return Optional.empty();
    }
    PracticeSessionEntity session = matching.get(0);
    if (!"PAPER".equals(session.getSourceType()) || !Objects.equals(session.getResumeId(), paper.getId())
        || !Objects.equals(session.getOwnerId(), paper.getOwnerId())
        || !Objects.equals(session.getPaperContentRevision(), paper.getContentRevision())
        || session.getTotalQuestions() == null || session.getTotalQuestions() <= 0) {
      return Optional.empty();
    }
    List<PaperAnalysisEntity> summaries = analyses.stream()
        .filter(analysis -> Objects.equals(analysis.getPracticeSessionId(), session.getSessionId()))
        .toList();
    if (summaries.size() != 1 || summaries.get(0).getSummary() == null
        || summaries.get(0).getSummary().isBlank()
        || !Objects.equals(summaries.get(0).getQuestionCount(), session.getTotalQuestions())) {
      return Optional.empty();
    }
    try {
      var questions = PaperTree.parse(objectMapper, session.getPaperJson()).flattenQuestions();
      if (questions.size() != session.getTotalQuestions() || questions.stream().anyMatch(
          question -> question.question() == null || question.question().isBlank()
              || question.questionIndex() < 0 || question.questionIndex() >= session.getTotalQuestions())
          || questions.stream().map(question -> question.questionIndex()).distinct().count() != questions.size()) {
        return Optional.empty();
      }
    } catch (BusinessException error) {
      return Optional.empty();
    }
    return Optional.of(session);
  }
}
