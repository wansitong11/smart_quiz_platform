package interview.guide.modules.resume;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.common.ai.AiCallContextHolder.AiCallContext;
import interview.guide.common.ai.AiCost;
import interview.guide.common.ai.AiCostControl;
import interview.guide.common.ai.AiCostEstimateInput;
import interview.guide.common.ai.AiFeature;
import interview.guide.common.result.Result;
import interview.guide.modules.practice.model.InterviewSessionDTO;
import interview.guide.modules.resume.service.PaperAttemptService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@Slf4j
@RestController
@RequiredArgsConstructor
public class PaperAttemptController {
  private final PaperAttemptService paperAttemptService;
  private final AiCostControl aiCostControl;

  @PostMapping("/api/interview/sessions/{sessionId}/attempts")
  @AiCost(feature = AiFeature.PAPER_EXTRACTION, operation = "startAttemptFromSession")
  public Result<InterviewSessionDTO> startAttempt(@PathVariable String sessionId) {
    log.info("再练一遍: 会话{}", sessionId);
    AiCallContext context = AiCallContextHolder.get();
    aiCostControl.reserveOrThrow(
        context == null ? null : context.operationId(),
        context == null ? null : context.userId(),
        AiFeature.PAPER_EXTRACTION,
        new AiCostEstimateInput(1L, null, null, null, null));
    try {
      return Result.success(paperAttemptService.startAttemptFromSession(sessionId));
    } finally {
      if (context != null && context.operationId() != null) {
        aiCostControl.finalize(context.operationId());
      }
    }
  }
}
