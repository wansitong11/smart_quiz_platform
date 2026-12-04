package interview.guide.modules.practice.model;

import java.time.LocalDateTime;

public record PaperDraftResponse(String sessionId, long revision, LocalDateTime savedAt, int savedCount) {}
