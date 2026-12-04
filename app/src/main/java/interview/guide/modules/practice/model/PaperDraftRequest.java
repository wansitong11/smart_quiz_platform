package interview.guide.modules.practice.model;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

public record PaperDraftRequest(
    @NotNull @Min(0) Long expectedRevision,
    @NotNull @Size(max = 200) @Valid List<BatchSubmitAnswerRequest.AnswerItem> answers
) {}
