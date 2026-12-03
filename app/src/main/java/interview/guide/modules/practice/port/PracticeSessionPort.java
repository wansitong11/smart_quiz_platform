package interview.guide.modules.practice.port;

import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.InterviewSessionDTO;
import interview.guide.modules.practice.model.PaperTree;
import java.util.List;

public interface PracticeSessionPort {
  InterviewSessionDTO createSessionFromQuestions(
      List<InterviewQuestionDTO> questions, PaperTree paperTree, String llmProvider,
      String skillId, String difficulty, Long knowledgeBaseId, String subjectCategory,
      Long paperId, String sourceType);

  InterviewSessionDTO getSession(String sessionId);

  void markPaperAttemptStarted(String sessionId);
}
