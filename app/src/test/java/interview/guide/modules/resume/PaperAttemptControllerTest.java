package interview.guide.modules.resume;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.assertj.core.api.Assertions.assertThat;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.common.ai.AiCallContextHolder.AiCallContext;
import interview.guide.common.ai.AiCostControl;
import interview.guide.common.ai.AiCostEstimateInput;
import interview.guide.common.ai.AiFeature;
import interview.guide.modules.practice.model.InterviewSessionDTO;
import interview.guide.modules.resume.service.PaperAttemptService;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.bind.annotation.PostMapping;
import interview.guide.common.ai.AiCost;

@ExtendWith(MockitoExtension.class)
class PaperAttemptControllerTest {
  @Mock private PaperAttemptService attemptService;
  @Mock private AiCostControl aiCostControl;

  @AfterEach
  void clearContext() {
    AiCallContextHolder.clear();
  }

  @Test
  @DisplayName("再练一遍入口保持原路径和计费标注")
  void preservesRouteAndCostAnnotation() throws NoSuchMethodException {
    var method = PaperAttemptController.class.getMethod("startAttempt", String.class);
    assertThat(method.getAnnotation(PostMapping.class).value())
        .containsExactly("/api/interview/sessions/{sessionId}/attempts");
    assertThat(method.getAnnotation(AiCost.class).feature()).isEqualTo(AiFeature.PAPER_EXTRACTION);
    assertThat(method.getAnnotation(AiCost.class).operation()).isEqualTo("startAttemptFromSession");
  }

  @Test
  @DisplayName("再练一遍入口先预占，无模型调用时立即释放")
  void reservesAndFinalizesStartAttempt() {
    AiCallContextHolder.set(new AiCallContext(
        7L, AiFeature.ANSWER_EVALUATE, "submit", "request-1", "operation-1", "SYNC"));
    InterviewSessionDTO session = new InterviewSessionDTO(
        "session-1", "", 0, 0, List.of(), InterviewSessionDTO.SessionStatus.CREATED,
        null, null, null, null);
    when(attemptService.startAttemptFromSession("session-1")).thenReturn(session);
    new PaperAttemptController(attemptService, aiCostControl).startAttempt("session-1");
    verify(aiCostControl).reserveOrThrow(
        eq("operation-1"), eq(7L), eq(AiFeature.PAPER_EXTRACTION), any(AiCostEstimateInput.class));
    verify(aiCostControl).finalize("operation-1");
  }
}
