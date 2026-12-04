package interview.guide.modules.practice.service;

import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.PaperNode;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.port.PaperAssetPort;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import interview.guide.modules.practice.service.EvaluationAssetReadService.EvaluationAccess;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("后台评分以持久任务归属和冻结引用授权历史素材")
class EvaluationAssetReadServiceTest {
  private final InterviewSessionRepository sessions = mock(InterviewSessionRepository.class);
  private final PaperAssetPort assets = mock(PaperAssetPort.class);
  private final ObjectMapper mapper = new ObjectMapper();
  private final EvaluationAssetReadService service = new EvaluationAssetReadService(sessions, assets, mapper);
  private final EvaluationAccess access = new EvaluationAccess("session", "task", "attempt");
  private PracticeSessionEntity session;

  @BeforeEach
  void setup() {
    session = new PracticeSessionEntity();
    session.setSessionId("session");
    session.setOwnerId(42L);
    session.setEvaluateTaskOwnerId(42L);
    session.setEvaluateTaskId("task");
    session.setEvaluateAttemptId("attempt");
    session.setEvaluateStatus(AsyncTaskStatus.PROCESSING);
    session.setResumeId(7L);
    PaperNode node = new PaperNode("material", PaperNode.TYPE_MATERIAL, 1, 1, true,
        "title-only-asset", null, "正文", new PaperNode.PaperMeta(null, 0, null,
            List.of("historical-asset"), null, null), null, null, List.of());
    session.setPaperJson(new PaperTree(1, PaperNode.paper("root", "试卷", null, List.of(node))).toJson(mapper));
    when(sessions.findBySessionId("session")).thenReturn(Optional.of(session));
  }

  @Test
  @DisplayName("没有请求上下文仍按持久 owner 和引用读取任意状态素材")
  void readsHistoryWithoutRequestIdentity() {
    PaperAssetPort.Asset asset = new PaperAssetPort.Asset("historical-asset", "FIGURE", "STEM", new byte[] {1});
    when(assets.findForGrading(7L, "historical-asset")).thenReturn(Optional.of(asset));

    var authorized = service.authorize(access).orElseThrow();
    assertThat(service.find(authorized, "historical-asset")).contains(asset);
    assertThat(service.find(authorized, "historical-asset")).contains(asset);

    verify(sessions).findBySessionId("session");
    verify(assets, never()).find(any(), any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"owner", "missing-owner", "task", "attempt", "status", "paper", "json"})
  @DisplayName("旧任务或不匹配归属只报告且不触发素材下载")
  void unprovenTaskCannotLoad(String mismatch) {
    switch (mismatch) {
      case "owner" -> session.setOwnerId(99L);
      case "missing-owner" -> session.setEvaluateTaskOwnerId(null);
      case "task" -> session.setEvaluateTaskId("new-task");
      case "attempt" -> session.setEvaluateAttemptId("new-attempt");
      case "status" -> session.setEvaluateStatus(AsyncTaskStatus.COMPLETED);
      case "paper" -> session.setResumeId(null);
      case "json" -> session.setPaperJson("invalid-json");
      default -> throw new IllegalArgumentException(mismatch);
    }

    assertThat(service.authorize(access)).isEmpty();

    verify(assets, never()).findForGrading(any(), any());
  }

  @Test
  @DisplayName("标题里的同名字符串不算素材引用")
  void titleTextNeverGrantsAccess() {
    var authorized = service.authorize(access).orElseThrow();
    assertThat(service.find(authorized, "title-only-asset")).isEmpty();

    verify(assets, never()).findForGrading(any(), any());
  }
}
