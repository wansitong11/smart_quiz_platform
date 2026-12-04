package interview.guide.modules.practice.model;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import lombok.Getter;

@Getter
public class PaperDraftConflictException extends BusinessException {
  private final PaperDraftConflict conflict;

  public PaperDraftConflictException(PaperDraftConflict conflict) {
    super(ErrorCode.INTERVIEW_ANSWER_REVISION_CONFLICT);
    this.conflict = conflict;
  }
}
