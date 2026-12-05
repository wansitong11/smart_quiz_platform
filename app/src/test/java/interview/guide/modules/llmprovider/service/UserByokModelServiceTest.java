package interview.guide.modules.llmprovider.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.TestUserModelRequest;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UpsertUserModelRequest;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UserByokModelsResponse;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UserModelSlotDTO;
import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.model.UserAiModelConfigEntity;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.UserAiModelConfigRepository;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("用户自配模型 Key 服务")
class UserByokModelServiceTest {

  private static final long USER_ID = 7L;
  /** 长度刻意超过 6 位，避免撞上"短 Key 全掩"分支而测不到首尾保留逻辑。 */
  private static final String PLAIN_API_KEY = "sk-test-key-abc9f0e12345";

  /** 文字槽位的 Key，用于和识图槽位区分，便于断言复用的是哪一份。 */
  private static final String TEXT_PLAIN_API_KEY = "sk-***";

  @Mock
  private UserAiModelConfigRepository configRepository;
  @Mock
  private LlmGlobalSettingRepository globalSettingRepository;

  private FakeEncryptionService fakeEncryption;
  private ApiKeyEncryptionService encryptionService;
  private RecordingProbe probe;
  private UserByokModelService service;

  @BeforeEach
  void setUp() {
    fakeEncryption = new FakeEncryptionService();
    encryptionService = fakeEncryption.stub();
    probe = new RecordingProbe();
    service = new UserByokModelService(
        configRepository, globalSettingRepository, encryptionService,
        new UserVendorCatalog(), probe);
  }

  // ===== 查询与脱敏 =====

  @Nested
  @DisplayName("查询我的模型配置")
  class GetMyModels {

    @Test
    @DisplayName("未配置任何槽位时返回空槽位并列出全部厂商")
    void returnsUnconfiguredSlotsWhenNothingSaved() {
      when(configRepository.findAllByUserId(USER_ID)).thenReturn(List.of());
      when(globalSettingRepository.findById(LlmGlobalSettingEntity.SINGLETON_ID))
          .thenReturn(Optional.empty());

      UserByokModelsResponse response = service.getMyModels(USER_ID);

      assertThat(response.allowPlatformFallback()).isTrue();
      assertThat(response.vendors()).hasSize(7);
      assertThat(response.text().configured()).isFalse();
      assertThat(response.text().enabled()).isFalse();
      assertThat(response.text().maskedApiKey()).isNull();
      assertThat(response.vision().configured()).isFalse();
    }

    @Test
    @DisplayName("已配置槽位只回脱敏 Key，绝不回明文")
    void masksApiKeyAndNeverReturnsPlainKey() {
      when(configRepository.findAllByUserId(USER_ID)).thenReturn(List.of(savedEntity(
          UserAiModelConfigEntity.TEXT, "dashscope", "qwen3.8-flash", PLAIN_API_KEY, true)));
      when(globalSettingRepository.findById(LlmGlobalSettingEntity.SINGLETON_ID))
          .thenReturn(Optional.of(LlmGlobalSettingEntity.builder()
              .id(LlmGlobalSettingEntity.SINGLETON_ID)
              .defaultChatProviderId("dashscope")
              .defaultEmbeddingProviderId("dashscope")
              .build()));

      UserByokModelsResponse response = service.getMyModels(USER_ID);

      UserModelSlotDTO text = response.text();
      assertThat(text.configured()).isTrue();
      assertThat(text.enabled()).isTrue();
      assertThat(text.vendorCode()).isEqualTo("dashscope");
      assertThat(text.vendorName()).isEqualTo("阿里云百炼");
      assertThat(text.modelName()).isEqualTo("qwen3.8-flash");
      assertThat(text.maskedApiKey()).isEqualTo("sk-***345");
      assertThat(text.maskedApiKey()).doesNotContain(PLAIN_API_KEY);
      assertThat(response.vision().configured()).isFalse();
    }

    @Test
    @DisplayName("读取全局兜底开关的当前值")
    void readsPlatformFallbackSwitch() {
      when(configRepository.findAllByUserId(USER_ID)).thenReturn(List.of());
      when(globalSettingRepository.findById(LlmGlobalSettingEntity.SINGLETON_ID))
          .thenReturn(Optional.of(LlmGlobalSettingEntity.builder()
              .id(LlmGlobalSettingEntity.SINGLETON_ID)
              .defaultChatProviderId("dashscope")
              .defaultEmbeddingProviderId("dashscope")
              .allowPlatformFallback(false)
              .build()));

      assertThat(service.getMyModels(USER_ID).allowPlatformFallback()).isFalse();
    }
  }

  // ===== 保存 =====

  @Nested
  @DisplayName("保存我的模型配置")
  class UpsertMyModel {

    @Test
    @DisplayName("首次保存会加密入库并默认启用")
    void encryptsAndSavesOnFirstUpsert() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.empty());

      UserModelSlotDTO slot = service.upsertMyModel(USER_ID, "text",
          new UpsertUserModelRequest("dashscope", "qwen3.8-flash", PLAIN_API_KEY, null, null));

      ArgumentCaptor<UserAiModelConfigEntity> captor =
          ArgumentCaptor.forClass(UserAiModelConfigEntity.class);
      verify(configRepository).save(captor.capture());
      UserAiModelConfigEntity saved = captor.getValue();
      assertThat(saved.getUserId()).isEqualTo(USER_ID);
      assertThat(saved.getModality()).isEqualTo("TEXT");
      assertThat(saved.getVendorCode()).isEqualTo("dashscope");
      assertThat(saved.getModelName()).isEqualTo("qwen3.8-flash");
      assertThat(saved.isEnabled()).isTrue();
      assertThat(saved.getApiKeyCiphertext()).isEqualTo(fakeEncryption.lastCiphertext);
      assertThat(saved.getApiKeyNonce()).isEqualTo(fakeEncryption.lastNonce);
      // 确实调用了加密服务，而不是把明文直接塞进实体
      verify(encryptionService).encrypt(PLAIN_API_KEY);
      assertThat(slot.maskedApiKey()).isEqualTo("sk-***345");
    }

    @Test
    @DisplayName("模型名去空格，超长直接拒绝")
    void trimsModelNameAndRejectsOversize() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.empty());

      service.upsertMyModel(USER_ID, "TEXT",
          new UpsertUserModelRequest("deepseek", "   deepseek-flash   ", PLAIN_API_KEY, null, null));

      ArgumentCaptor<UserAiModelConfigEntity> captor =
          ArgumentCaptor.forClass(UserAiModelConfigEntity.class);
      verify(configRepository).save(captor.capture());
      assertThat(captor.getValue().getModelName()).isEqualTo("deepseek-flash");

      String tooLong = "m".repeat(129);
      assertThatThrownBy(() -> service.upsertMyModel(USER_ID, "TEXT",
          new UpsertUserModelRequest("deepseek", tooLong, PLAIN_API_KEY, null, null)))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("模型名长度不能超过");
    }

    @Test
    @DisplayName("非法模态与未知厂商一律拒绝")
    void rejectsIllegalModalityAndUnknownVendor() {
      assertThatThrownBy(() -> service.upsertMyModel(USER_ID, "AUDIO",
          new UpsertUserModelRequest("dashscope", "qwen3.8-flash", PLAIN_API_KEY, null, null)))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("模态仅支持 TEXT / VISION");

      assertThatThrownBy(() -> service.upsertMyModel(USER_ID, "TEXT",
          new UpsertUserModelRequest("evil-vendor", "gpt-4o", PLAIN_API_KEY, null, null)))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("不在支持的白名单内");

      verify(configRepository, org.mockito.Mockito.never()).save(any());
    }

    @Test
    @DisplayName("首次创建且不填 Key 会被拒绝")
    void rejectsMissingKeyOnFirstUpsert() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.empty());

      assertThatThrownBy(() -> service.upsertMyModel(USER_ID, "TEXT",
          new UpsertUserModelRequest("dashscope", "qwen3.8-flash", "  ", null, null)))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("请填写 API Key");
      verify(configRepository, org.mockito.Mockito.never()).save(any());
    }

    @Test
    @DisplayName("切换厂商但不重新填 Key 会被拒绝，避免把旧厂商密钥错发")
    void rejectsVendorSwitchWithoutNewKey() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.TEXT, "dashscope", "qwen3.8-flash", PLAIN_API_KEY, true)));

      assertThatThrownBy(() -> service.upsertMyModel(USER_ID, "TEXT",
          new UpsertUserModelRequest("kimi", "kimi-k3", null, null, true)))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("切换厂商时请重新填写 API Key");
      verify(configRepository, org.mockito.Mockito.never()).save(any());
    }

    @Test
    @DisplayName("同厂商只改模型名时沿用旧密文，不重新加密")
    void reusesStoredCiphertextWhenVendorUnchanged() {
      UserAiModelConfigEntity existing =
          savedEntity(UserAiModelConfigEntity.TEXT, "dashscope", "qwen3.8-flash", PLAIN_API_KEY, true);
      String originalCiphertext = existing.getApiKeyCiphertext();
      String originalNonce = existing.getApiKeyNonce();
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(existing));

      service.upsertMyModel(USER_ID, "TEXT",
          new UpsertUserModelRequest("dashscope", "qwen3.7-plus", null, null, false));

      ArgumentCaptor<UserAiModelConfigEntity> captor =
          ArgumentCaptor.forClass(UserAiModelConfigEntity.class);
      verify(configRepository).save(captor.capture());
      assertThat(captor.getValue().getModelName()).isEqualTo("qwen3.7-plus");
      assertThat(captor.getValue().isEnabled()).isFalse();
      assertThat(captor.getValue().getApiKeyCiphertext()).isEqualTo(originalCiphertext);
      assertThat(captor.getValue().getApiKeyNonce()).isEqualTo(originalNonce);
      assertThat(captor.getValue().getApiKeyNonce()).isEqualTo(originalNonce);
    }

    @Test
    @DisplayName("识图复用文字 Key 成功时会生成新 nonce，避免 GCM nonce 复用")
    void reusesTextKeyWithFreshNonceForSameVendor() {
      UserAiModelConfigEntity text =
          savedEntity(UserAiModelConfigEntity.TEXT, "dashscope", "qwen3.8-flash", PLAIN_API_KEY, true);
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(text));
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.VISION))
          .thenReturn(Optional.empty());

      service.upsertMyModel(USER_ID, "VISION",
          new UpsertUserModelRequest("dashscope", "qwen3.8-flash", null, true, null));

      ArgumentCaptor<UserAiModelConfigEntity> captor =
          ArgumentCaptor.forClass(UserAiModelConfigEntity.class);
      verify(configRepository).save(captor.capture());
      UserAiModelConfigEntity saved = captor.getValue();
      assertThat(saved.getModality()).isEqualTo("VISION");
      assertThat(saved.getApiKeyCiphertext()).isEqualTo(fakeEncryption.lastCiphertext);
      // 复用文字 Key 时重新加密并换新 nonce，避免两行共用同一 GCM nonce
      assertThat(saved.getApiKeyNonce()).isNotEqualTo(text.getApiKeyNonce());
      assertThat(saved.getApiKeyNonce()).isEqualTo(fakeEncryption.lastNonce);
      verify(encryptionService).encrypt(PLAIN_API_KEY);
    }

    @Test
    @DisplayName("没有文字配置或跨厂商复用识图 Key 都会被拒绝")
    void rejectsCrossVendorOrMissingTextKeyReuse() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.empty());
      assertThatThrownBy(() -> service.upsertMyModel(USER_ID, "VISION",
          new UpsertUserModelRequest("dashscope", "qwen3.8-flash", null, true, null)))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("请先保存文字模型配置后再复用其 API Key");

      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.TEXT, "dashscope", "qwen3.8-flash", PLAIN_API_KEY, true)));
      assertThatThrownBy(() -> service.upsertMyModel(USER_ID, "VISION",
          new UpsertUserModelRequest("kimi", "kimi-k3", null, true, null)))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("复用文字模型 Key 时，识图厂商必须与文字模型一致");
      verify(configRepository, org.mockito.Mockito.never()).save(any());
    }

    @Test
    @DisplayName("显式 enabled=false 会照实保存")
    void honoursExplicitDisabledFlag() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.empty());

      UserModelSlotDTO slot = service.upsertMyModel(USER_ID, "TEXT",
          new UpsertUserModelRequest("minimax", "MiniMax-M3", PLAIN_API_KEY, null, false));

      assertThat(slot.enabled()).isFalse();
      assertThat(slot.vendorName()).isEqualTo("MiniMax");
    }
  }

  // ===== 删除 =====

  @Test
  @DisplayName("删除只按当前用户与该模态隔离")
  void deletesScopedToCurrentUserAndModality() {
    service.deleteMyModel(USER_ID, " vision ");

    verify(configRepository).deleteByUserIdAndModality(USER_ID, "VISION");
    verify(configRepository, org.mockito.Mockito.never())
        .deleteByUserIdAndModality(eq(USER_ID), eq("TEXT"));
  }

  @Test
  @DisplayName("非法模态不允许触发删除")
  void rejectsIllegalModalityOnDelete() {
    assertThatThrownBy(() -> service.deleteMyModel(USER_ID, "TEXTS"))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("模态仅支持 TEXT / VISION");
    verify(configRepository, org.mockito.Mockito.never())
        .deleteByUserIdAndModality(any(), anyString());
  }

  // ===== 连通性测试 =====

  @Nested
  @DisplayName("连通性测试")
  class TestMyModel {

    @Test
    @DisplayName("未保存配置时直接报错，不发外部请求")
    void requiresSavedConfigWhenNoDraftProvided() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.empty());

      assertThatThrownBy(() -> service.testMyModel(USER_ID, "TEXT", null))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("请先保存该模态的模型配置后再测试");
      assertThat(probe.invocations).isEmpty();
    }

    @Test
    @DisplayName("用已保存配置测试：目标是官方地址，请求体是纯文本且关掉思考链")
    void testsSavedTextConfigAgainstOfficialEndpoint() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.TEXT, "dashscope", "qwen3.8-flash", PLAIN_API_KEY, true)));

      ProviderTestResult result = service.testMyModel(USER_ID, "TEXT", null);

      assertThat(result.success()).isTrue();
      assertThat(result.model()).isEqualTo("qwen3.8-flash");
      assertThat(probe.invocations).hasSize(1);
      RecordingProbe.Invocation invocation = probe.invocations.get(0);
      assertThat(invocation.targetUrl())
          .isEqualTo("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions");
      assertThat(invocation.apiKey()).isEqualTo(PLAIN_API_KEY);
      assertThat(invocation.body())
          .containsEntry("model", "qwen3.8-flash")
          .containsEntry("max_tokens", 16)
          .containsEntry("enable_thinking", false);
      assertThat(userMessageContent(invocation.body())).isEqualTo("Reply with OK only.");
    }

    @Test
    @DisplayName("识图测试带合法 1x1 PNG，且不带 detail: auto")
    void visionTestUsesRealPngWithoutAutoDetail() throws Exception {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.VISION))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.VISION, "minimax", "MiniMax-M3.1-Flash", PLAIN_API_KEY, true)));

      ProviderTestResult result = service.testMyModel(USER_ID, "VISION", null);

      assertThat(result.success()).isTrue();
      RecordingProbe.Invocation invocation = probe.invocations.get(0);
      assertThat(invocation.targetUrl())
          .isEqualTo("https://api.minimaxi.com/v1/chat/completions");

      Object content = userMessageContent(invocation.body());
      assertThat(content).isInstanceOf(List.class);
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> parts = (List<Map<String, Object>>) content;
      assertThat(parts).hasSize(2);
      assertThat(parts.get(0)).containsEntry("type", "text").containsEntry("text", "Reply OK");

      @SuppressWarnings("unchecked")
      Map<String, Object> imageUrl = (Map<String, Object>) parts.get(1).get("image_url");
      String dataUrl = (String) imageUrl.get("url");
      assertThat(dataUrl).startsWith("data:image/png;base64,");
      String base64 = dataUrl.substring("data:image/png;base64,".length());
      byte[] png = java.util.Base64.getDecoder().decode(base64);
      assertThat(png).hasSize(70);
      assertThat(png[0]).isEqualTo((byte) 0x89);
      assertThat(png[1]).isEqualTo((byte) 0x50);
      assertThat(png[2]).isEqualTo((byte) 0x4E);
      assertThat(png[3]).isEqualTo((byte) 0x47);

      // MiniMax 等厂商不接受 detail 字段，整个请求体都不能出现
      assertThat(invocation.body()).doesNotContainKey("detail");
      assertThat(parts.get(1)).doesNotContainKey("detail");
      assertThat(imageUrl).doesNotContainKey("detail");
      assertThat((Double) invocation.body().get("temperature")).isGreaterThan(0.0);
    }

    @Test
    @DisplayName("智谱关思考链用 thinking 字段，Kimi 温度固定 1.0")
    void appliesThinkingAndTemperaturePerVendor() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.TEXT, "zhipu", "glm-5.3-flash", PLAIN_API_KEY, true)));
      service.testMyModel(USER_ID, "TEXT", null);
      assertThat(probe.invocations.get(0).body())
          .containsEntry("thinking", Map.of("type", "disabled"));

      probe.invocations.clear();
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.TEXT, "kimi", "kimi-k3", PLAIN_API_KEY, true)));
      service.testMyModel(USER_ID, "TEXT", null);
      assertThat(probe.invocations.get(0).body())
          .containsEntry("temperature", 1.0)
          .doesNotContainKey("enable_thinking")
          .doesNotContainKey("thinking");
    }

    @Test
    @DisplayName("草稿测试遵循同厂商校验与切厂商必须传新 Key 的规则")
    void draftTestFollowsSameKeySafetyRules() {
      assertThatThrownBy(() -> service.testMyModel(USER_ID, "TEXT",
          new TestUserModelRequest("openai", "gpt-4o", PLAIN_API_KEY, null)))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("不在支持的白名单内");

      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.TEXT, "dashscope", "qwen3.8-flash", PLAIN_API_KEY, true)));
      assertThatThrownBy(() -> service.testMyModel(USER_ID, "TEXT",
          new TestUserModelRequest("kimi", "kimi-k3", null, null)))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("切换厂商时请重新填写 API Key");
      assertThat(probe.invocations).isEmpty();
    }

    @Test
    @DisplayName("同厂商只改模型名且不填 Key 时，解密已存 Key 探测新模型")
    void sameVendorModelRenameWithoutKeyDecryptsStoredKey() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.TEXT, "dashscope", "qwen3.8-flash", PLAIN_API_KEY, true)));

      ProviderTestResult result = service.testMyModel(USER_ID, "TEXT",
          new TestUserModelRequest("dashscope", "qwen3.7-plus", null, null));

      assertThat(result.success()).isTrue();
      assertThat(result.model()).isEqualTo("qwen3.7-plus");
      assertThat(probe.invocations).hasSize(1);
      RecordingProbe.Invocation invocation = probe.invocations.get(0);
      assertThat(invocation.apiKey()).isEqualTo(PLAIN_API_KEY);
      assertThat(invocation.body()).containsEntry("model", "qwen3.7-plus");
    }

    @Test
    @DisplayName("只传新 apiKey 时沿用已保存厂商与模型名，并用新 Key 探测")
    void draftApiKeyOnlyUsesSavedVendorAndModel() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.TEXT, "dashscope", "qwen3.8-flash", PLAIN_API_KEY, true)));

      String newApiKey = "sk-***";
      ProviderTestResult result = service.testMyModel(USER_ID, "TEXT",
          new TestUserModelRequest(null, null, newApiKey, null));

      assertThat(result.success()).isTrue();
      assertThat(result.model()).isEqualTo("qwen3.8-flash");
      RecordingProbe.Invocation invocation = probe.invocations.get(0);
      assertThat(invocation.apiKey()).isEqualTo(newApiKey);
      assertThat(invocation.targetUrl())
          .isEqualTo("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions");
      assertThat(invocation.apiKey()).isNotEqualTo(PLAIN_API_KEY);
    }

    @Test
    @DisplayName("只勾 reuseTextKey 时按同厂商复用文字 Key 探测")
    void reuseTextKeyOnlyDraftIsHonoured() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.VISION))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.VISION, "kimi", "kimi-k3", PLAIN_API_KEY, true)));
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.TEXT, "kimi", "kimi-k3", TEXT_PLAIN_API_KEY, true)));

      ProviderTestResult result = service.testMyModel(USER_ID, "VISION",
          new TestUserModelRequest(null, null, null, true));

      assertThat(result.success()).isTrue();
      RecordingProbe.Invocation invocation = probe.invocations.get(0);
      assertThat(invocation.apiKey()).isEqualTo(TEXT_PLAIN_API_KEY);
      assertThat(invocation.apiKey()).isNotEqualTo(PLAIN_API_KEY);
      assertThat(invocation.body()).containsEntry("model", "kimi-k3");
    }

    @Test
    @DisplayName("草稿缺厂商与模型名且无已保存配置时给出明确提示")
    void draftWithoutSavedConfigRequiresVendorAndModel() {
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.empty());

      assertThatThrownBy(() -> service.testMyModel(USER_ID, "TEXT",
          new TestUserModelRequest(null, null, PLAIN_API_KEY, null)))
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("请填写厂商编码");
      assertThat(probe.invocations).isEmpty();
    }

    @Test
    @DisplayName("失败信息不会泄露明文 Key")
    void failureMessageNeverLeaksPlainKey() {
      probe.failure = new IllegalStateException("upstream echoed " + PLAIN_API_KEY);
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.TEXT, "dashscope", "qwen3.8-flash", PLAIN_API_KEY, true)));

      ProviderTestResult result = service.testMyModel(USER_ID, "TEXT", null);

      assertThat(result.success()).isFalse();
      assertThat(result.message()).doesNotContain(PLAIN_API_KEY);
      assertThat(result.message()).contains("连接失败");
      assertThat(result.model()).isEqualTo("qwen3.8-flash");
    }

    @Test
    @DisplayName("异常消息为空时给出兜底文案")
    void fallsBackWhenFailureMessageBlank() {
      probe.failure = new IllegalStateException("  ");
      when(configRepository.findByUserIdAndModality(USER_ID, UserAiModelConfigEntity.TEXT))
          .thenReturn(Optional.of(savedEntity(
              UserAiModelConfigEntity.TEXT, "deepseek", "deepseek-flash", PLAIN_API_KEY, true)));

      assertThat(service.testMyModel(USER_ID, "TEXT", null).message()).contains("未知错误");
    }
  }

  @Test
  @DisplayName("脱敏规则：长度不足 6 位全掩，其余保留首尾各 3 位")
  void masksShortKeysCompletely() {
    assertThat(service.maskApiKey(null)).isEqualTo("***");
    assertThat(service.maskApiKey("")).isEqualTo("***");
    assertThat(service.maskApiKey("abc")).isEqualTo("***");
    assertThat(service.maskApiKey("abcdef")).isEqualTo("***");
    assertThat(service.maskApiKey("abcdefg")).isEqualTo("abc***efg");
  }

  @Test
  @DisplayName("测试图片 Base64 是合法 1x1 PNG")
  void testImageIsAValidPng() {
    byte[] png = java.util.Base64.getDecoder().decode(UserByokModelService.TEST_IMAGE_BASE64);

    assertThat(png).hasSize(70);
    assertThat(png[0]).isEqualTo((byte) 0x89);
    assertThat(new String(png, 1, 3, java.nio.charset.StandardCharsets.US_ASCII))
        .isEqualTo("PNG");
  }

  /**
   * 回归保护：连通性测试的探针不能做成注入参数，否则容器里没有对应 Bean，应用启动直接失败。
   */
  @Nested
  @DisplayName("Spring 装配")
  class SpringWiring {

    @Test
    @DisplayName("容器里没有探针 Bean 时也能正常装配并查询")
    void assemblesWithoutProbeBean() {
      try (var context = new org.springframework.context.annotation
          .AnnotationConfigApplicationContext(WiringConfiguration.class)) {
        UserByokModelService wired = context.getBean(UserByokModelService.class);

        assertThat(wired).isNotNull();
        assertThat(wired.getMyModels(1L)).isNotNull();
      }
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.context.annotation.Import(
        {UserByokModelService.class, UserVendorCatalog.class})
    static class WiringConfiguration {

      @org.springframework.context.annotation.Bean
      UserAiModelConfigRepository userAiModelConfigRepository() {
        UserAiModelConfigRepository repository = mock(UserAiModelConfigRepository.class);
        when(repository.findAllByUserId(any())).thenReturn(List.of());
        return repository;
      }

      @org.springframework.context.annotation.Bean
      LlmGlobalSettingRepository llmGlobalSettingRepository() {
        return mock(LlmGlobalSettingRepository.class);
      }

      @org.springframework.context.annotation.Bean
      ApiKeyEncryptionService apiKeyEncryptionService() {
        return mock(ApiKeyEncryptionService.class);
      }
    }
  }

  private static Object userMessageContent(Map<String, Object> body) {
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> messages = (List<Map<String, Object>>) body.get("messages");
    assertThat(messages).hasSize(1);
    assertThat(messages.get(0)).containsEntry("role", "user");
    return messages.get(0).get("content");
  }

  /** 造一行已保存的配置：密文用 "cipher:<明文>" 形式，和 FakeEncryptionService 的解密约定一致。 */
  private static UserAiModelConfigEntity savedEntity(
      String modality, String vendorCode, String modelName, String plainApiKey, boolean enabled) {
    return UserAiModelConfigEntity.builder()
        .id(1L)
        .userId(USER_ID)
        .modality(modality)
        .vendorCode(vendorCode)
        .modelName(modelName)
        .apiKeyCiphertext("cipher:" + plainApiKey)
        .apiKeyNonce("nonce-fixed")
        .enabled(enabled)
        .build();
  }

  /**
   * 假加密服务：每次加密都换一个新 nonce，并记录 nonce/ciphertext 供断言。
   * 用 Mockito 打桩，避免在测试里手抄一遍 AES-GCM。
   */
  static class FakeEncryptionService {

    private final AtomicInteger nonceSequence = new AtomicInteger();
    String lastNonce;
    String lastCiphertext;

    ApiKeyEncryptionService stub() {
      ApiKeyEncryptionService stub = org.mockito.Mockito.mock(ApiKeyEncryptionService.class);
      // 拒绝类用例走不到加解密，用 lenient 避免 Mockito 误报"多余打桩"
      org.mockito.Mockito.lenient().when(stub.encrypt(anyString())).thenAnswer(invocation -> {
        // 真实实现每次加密都用新随机 nonce；这里用递增序号，方便断言"没有复用 nonce"
        lastNonce = "nonce-" + nonceSequence.incrementAndGet();
        lastCiphertext = "cipher:" + invocation.getArgument(0);
        return new ApiKeyEncryptionService.EncryptedValue(lastNonce, lastCiphertext);
      });
      org.mockito.Mockito.lenient().when(stub.decrypt(anyString(), anyString())).thenAnswer(invocation -> {
        String ciphertext = invocation.getArgument(1);
        return ciphertext.startsWith("cipher:") ? ciphertext.substring("cipher:".length()) : ciphertext;
      });
      return stub;
    }
  }

  /** 记录测试请求体而不发真网请求。 */
  static class RecordingProbe implements UserByokModelService.ChatCompletionProbe {

    record Invocation(String targetUrl, String apiKey, Map<String, Object> body) {
    }

    final List<Invocation> invocations = new ArrayList<>();
    RuntimeException failure;

    @Override
    public String send(String targetUrl, String plainApiKey, Map<String, Object> requestBody) {
      invocations.add(new Invocation(targetUrl, plainApiKey, new LinkedHashMap<>(requestBody)));
      if (failure != null) {
        throw failure;
      }
      return "{\"ok\":true}";
    }
  }
}
