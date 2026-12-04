package interview.guide.modules.practice.model;

import java.util.List;

public record PaperDraftConflict(long revision, List<BatchSubmitAnswerRequest.AnswerItem> answers) {}
