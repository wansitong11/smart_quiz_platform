package interview.guide.modules.llmprovider.controller;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.security.AuthUserPrincipal;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.TestUserModelRequest;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UpsertUserModelRequest;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UserByokModelsResponse;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UserModelSlotDTO;
import interview.guide.modules.llmprovider.service.UserByokModelService;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("用户自配模型接口")
class UserByokModelControllerTest {

  private static final long USER_ID = 42L;

  @Mock
  private UserByokModelService service;

  @InjectMocks
  private UserByokModelController controller;

  @BeforeEach
  void setUp() {
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(
            new AuthUserPrincipal(USER_ID, "student", "考生", Set.of("ROLE_USER"), Set.of()),
            null));
  }

  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  @Test
  @DisplayName("查询接口用登录态用户 ID 委托 Service")
  void getMyModelsUsesCurrentUserId() {
    UserByokModelsResponse response = new UserByokModelsResponse(true, List.of(), null, null);
    when(service.getMyModels(USER_ID)).thenReturn(response);

    var result = controller.getMyModels();

    assertThat(result.getCode()).isEqualTo(200);
    assertThat(result.getData()).isSameAs(response);
    verify(service).getMyModels(USER_ID);
  }

  @Test
  @DisplayName("保存接口把登录态用户 ID 与路径模态一并传给 Service")
  void upsertUsesCurrentUserId() {
    UpsertUserModelRequest request =
        new UpsertUserModelRequest("dashscope", "qwen3.8-flash", "sk-***", null, true);
    UserModelSlotDTO slot =
        new UserModelSlotDTO("TEXT", "dashscope", "阿里云百炼", "qwen3.8-flash", "sk-***345",
            true, true, null);
    when(service.upsertMyModel(USER_ID, "TEXT", request)).thenReturn(slot);

    var result = controller.upsertMyModel("TEXT", request);

    assertThat(result.getData()).isSameAs(slot);
    verify(service).upsertMyModel(USER_ID, "TEXT", request);
  }

  @Test
  @DisplayName("删除接口只传当前用户的模态")
  void deleteUsesCurrentUserId() {
    controller.deleteMyModel("VISION");

    verify(service).deleteMyModel(USER_ID, "VISION");
  }

  @Test
  @DisplayName("测试接口允许空请求体（直接测已保存配置）")
  void testAllowsNullBody() {
    ProviderTestResult testResult =
        ProviderTestResult.builder().success(true).message("连接成功").model("qwen3.8-flash").build();
    when(service.testMyModel(USER_ID, "TEXT", null)).thenReturn(testResult);

    var result = controller.testMyModel("TEXT", null);

    assertThat(result.getData().success()).isTrue();
    verify(service).testMyModel(USER_ID, "TEXT", null);
  }

  @Test
  @DisplayName("未登录时取不到用户 ID，不会落到任何 Service 调用")
  void rejectsAnonymousCaller() {
    SecurityContextHolder.clearContext();

    org.assertj.core.api.Assertions.assertThatThrownBy(controller::getMyModels)
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("登录状态无效");
  }

  @Test
  @DisplayName("管理员调用时也只操作自己那一行，不接受别人的用户 ID")
  void adminStillOperatesOnOwnRow() {
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(
            new AuthUserPrincipal(99L, "admin", "管理员", Set.of("ROLE_ADMIN"),
                Set.of("provider:manage")),
            null));
    when(service.getMyModels(99L)).thenReturn(new UserByokModelsResponse(true, List.of(), null, null));

    assertThat(controller.getMyModels().getData()).isNotNull();
    verify(service).getMyModels(99L);
  }

  @Test
  @DisplayName("ErrorCode 未登录语义保持既有约定")
  void unauthorizedErrorCodeIsStable() {
    assertThat(ErrorCode.AUTH_TOKEN_INVALID.getCode()).isEqualTo(12002);
  }
}
