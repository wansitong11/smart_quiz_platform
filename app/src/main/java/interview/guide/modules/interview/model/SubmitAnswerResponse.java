package interview.guide.modules.interview.model;

import interview.guide.modules.practice.model.InterviewQuestionDTO;

/**
 * 提交答案响应
 */
public record SubmitAnswerResponse(
    boolean hasNextQuestion,
    InterviewQuestionDTO nextQuestion,
    int currentIndex,
    int totalQuestions
) {}
