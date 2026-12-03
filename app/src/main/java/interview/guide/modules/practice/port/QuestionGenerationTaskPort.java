package interview.guide.modules.practice.port;

public interface QuestionGenerationTaskPort {
  boolean sendQuestionGenTask(String sessionId);
}
