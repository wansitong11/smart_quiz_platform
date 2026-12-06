package interview.guide.modules.llmprovider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.common.ai.AiCallContextHolder.AiCallContext;
import interview.guide.common.ai.AiFeature;
import interview.guide.common.ai.AiUserTierResolver;
import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.config.LlmProviderProperties.ProviderConfig;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.model.UserAiModelConfigEntity;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.UserAiModelConfigRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

@DisplayName("用户自配模型：路由优先级、有界缓存与厂商参数")
class ByokRoutingAndCacheTest {

  private static final long USER = 7L;

  private enum Role { FREE, AUTHORIZED, ADMIN }

  private final UserAiModelConfigRepository byokRepo = mock(UserAiModelConfigRepository.class);
  private final LlmGlobalSettingRepository settings = mock(LlmGlobalSettingRepository.class);
  private final ApiKeyEncryptionService encryption = mock(ApiKeyEncryptionService.class);
  private final AiUserTierResolver tier = mock(AiUserTierResolver.class);
  private final UserVendorCatalog vendors = new UserVendorCatalog();
  private final LlmProviderProperties properties = platformProperties();
  private final ChatClientFactory factory = new ChatClientFactory(properties, null, settings, null,
      encryption, null, null, null, null, null, byokRepo, vendors);

  @AfterEach
  void tearDown() {
    AiCallContextHolder.clear();
  }

  private static LlmProviderProperties platformProperties() {
    LlmProviderProperties p = new LlmProviderProperties();
    Map<String, ProviderConfig> providers = new HashMap<>();
    for (String id : new String[] {"dashscope", "dashscope-3.7"}) {
      ProviderConfig c = new ProviderConfig();
      c.setBaseUrl("https://platform.example.com/v1");
      c.setApiKey("platform-key");
      c.setModel("platform-model");
      c.setEmbeddingModel("text-embedding-v3");
      c.setSupportsEmbedding(true);
      providers.put(id, c);
    }
    p.setProviders(providers);
    return p;
  }

  private void asUser(Long userId, Role role) {
    when(tier.isFreeTier(userId)).thenReturn(role == Role.FREE);
    when(tier.isAuthorizedTier(userId)).thenReturn(role == Role.AUTHORIZED);
    factory.setAiUserTierResolver(tier);
    AiCallContextHolder.set(new AiCallContext(userId, AiFeature.KB_QA, "t", "r", "o", "SYNC"));
  }

  private void fallback(boolean allow) {
    when(settings.findById(LlmGlobalSettingEntity.SINGLETON_ID)).thenReturn(Optional.of(
        LlmGlobalSettingEntity.builder().id(1L).defaultChatProviderId("dashscope")
            .defaultEmbeddingProviderId("dashscope").allowPlatformFallback(allow).build()));
  }

  private UserAiModelConfigEntity row(long userId, String modality, boolean enabled, String nonce) {
    UserAiModelConfigEntity e = UserAiModelConfigEntity.builder().userId(userId).modality(modality)
        .vendorCode("dashscope").modelName("qwen3.8-flash").apiKeyCiphertext("cipher")
        .apiKeyNonce(nonce).enabled(enabled).updatedAt(LocalDateTime.of(2026, 1, 1, 0, 0)).build();
    when(byokRepo.findByUserIdAndModality(userId, modality)).thenReturn(Optional.of(e));
    when(encryption.decrypt(anyString(), anyString())).thenReturn("sk-user");
    return e;
  }

  @Test
  @DisplayName("路由矩阵：角色 × 是否自配 × 启用 × 平台兜底开关")
  void routingMatrix() {
    for (Role role : Role.values()) {
      for (String rowState : new String[] {"none", "enabled", "disabled"}) {
        for (boolean allow : new boolean[] {true, false}) {
          String label = role + "/" + rowState + "/fallback=" + allow;
          ByokRoutingAndCacheTest scenario = new ByokRoutingAndCacheTest();
          scenario.asUser(USER, role);
          scenario.fallback(allow);
          if (!rowState.equals("none")) {
            scenario.row(USER, UserAiModelConfigEntity.TEXT, rowState.equals("enabled"), "n1");
          }
          boolean byok = rowState.equals("enabled");
          assertThat(scenario.factory.isCurrentUserUsingByok("TEXT")).as(label).isEqualTo(byok);
          if (byok) {
            assertThat(scenario.factory.getCurrentUserChatProviderId()).as(label)
                .isEqualTo("byok:dashscope");
            assertThat(scenario.factory.getDefaultChatClient()).as(label).isNotNull();
          } else if (role == Role.FREE && !allow) {
            assertThatThrownBy(scenario.factory::getDefaultChatClient).as(label)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getCode())
                .isEqualTo(ErrorCode.AI_BYOK_REQUIRED.getCode());
          } else {
            assertThat(scenario.factory.getDefaultChatClient()).as(label).isNotNull();
            assertThat(scenario.factory.getCurrentUserChatProviderId()).as(label)
                .doesNotStartWith("byok:");
          }
        }
      }
    }
  }

  @Test
  @DisplayName("系统任务（无 userId）不受兜底开关阻断，也不查 BYOK")
  void systemTaskIgnoresFallbackSwitch() {
    fallback(false);
    factory.setAiUserTierResolver(tier);

    assertThat(factory.getDefaultChatClient()).isNotNull();
    verify(byokRepo, never()).findByUserIdAndModality(anyLong(), anyString());
  }

  @Test
  @DisplayName("文字与识图独立判定：只配文字时识图仍走平台")
  void textAndVisionRouteIndependently() {
    asUser(USER, Role.ADMIN);
    row(USER, UserAiModelConfigEntity.TEXT, true, "n1");

    assertThat(factory.isUserUsingByok(USER, "TEXT")).isTrue();
    assertThat(factory.isUserUsingByok(USER, "VISION")).isFalse();
    assertThatThrownBy(factory::getDefaultVisionChatClient)
        .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode())
            .isEqualTo(ErrorCode.VISION_PROVIDER_NOT_CONFIGURED.getCode()));

    row(USER, UserAiModelConfigEntity.VISION, true, "v1");
    assertThat(factory.getDefaultVisionChatClient()).isNotNull();
    assertThat(factory.getCurrentUserVisionProviderId()).isEqualTo("byok:dashscope");
    assertThat(factory.getCurrentUserVisionModelName()).isEqualTo("qwen3.8-flash");
  }

  @Test
  @DisplayName("Embedding 始终走平台：不读 BYOK，也不受兜底开关影响")
  void embeddingAlwaysUsesPlatform() {
    asUser(USER, Role.FREE);
    fallback(false);
    row(USER, UserAiModelConfigEntity.TEXT, true, "n1");

    assertThat(factory.getEmbeddingModel("dashscope")).isNotNull();
    assertThat(factory.getDefaultEmbeddingModel()).isNotNull();
  }

  @Test
  @DisplayName("元信息与管理端兼容：BYOK 返回 byok: 前缀，按用户解析仍返回平台 Provider")
  void metadataAndAdminCompatibility() {
    asUser(USER, Role.ADMIN);
    row(USER, UserAiModelConfigEntity.TEXT, true, "n1");

    assertThat(factory.getCurrentUserChatProviderId()).isEqualTo("byok:dashscope");
    assertThat(factory.getCurrentUserChatModelName()).isEqualTo("qwen3.8-flash");
    assertThat(factory.resolveChatProviderIdForUser(USER)).isEqualTo("dashscope");
    LlmProviderRegistry registry = new LlmProviderRegistry(factory);
    assertThat(registry.isCurrentUserUsingByok("TEXT")).isTrue();
    assertThat(registry.isUserUsingByok(USER, "VISION")).isFalse();
  }

  @Test
  @DisplayName("改 Key 后自然切换新客户端，平台缓存不受影响")
  void keyChangeSwitchesClientWithoutTouchingPlatformCache() {
    asUser(USER, Role.ADMIN);
    UserAiModelConfigEntity entity = row(USER, UserAiModelConfigEntity.TEXT, true, "n1");
    ChatClient platform = factory.getChatClient("dashscope");

    ChatClient first = factory.getPlainChatClient();
    assertThat(factory.getPlainChatClient()).isSameAs(first);

    entity.setApiKeyNonce("n2");
    ChatClient afterKeyChange = factory.getPlainChatClient();
    assertThat(afterKeyChange).isNotSameAs(first);

    entity.setUpdatedAt(entity.getUpdatedAt().plusMinutes(1));
    assertThat(factory.getPlainChatClient()).isNotSameAs(afterKeyChange);
    assertThat(factory.getChatClient("dashscope")).isSameAs(platform);

    entity.setEnabled(false);
    assertThat(factory.isCurrentUserUsingByok("TEXT")).isFalse();
  }

  @Test
  @DisplayName("有界缓存：超过容量 LRU 淘汰，空闲超时过期")
  void boundedCacheEvictsAndExpires() {
    MutableClock clock = new MutableClock();
    factory.replaceByokCaches(2, Duration.ofMinutes(15), clock);
    for (long u = 1; u <= 3; u++) {
      row(u, UserAiModelConfigEntity.TEXT, true, "n" + u);
      asUser(u, Role.ADMIN);
      factory.getPlainChatClient();
    }
    assertThat(factory.byokClientCacheSize()).isEqualTo(2);

    clock.advance(Duration.ofMinutes(16));
    assertThat(factory.byokClientCacheSize()).isZero();
  }

  @Test
  @DisplayName("BoundedTtlCache：访问刷新 LRU 顺序")
  void cacheRefreshesRecency() {
    BoundedTtlCache<String, String> cache =
        new BoundedTtlCache<>(2, Duration.ofMinutes(15), new MutableClock());
    cache.get("a", () -> "A");
    cache.get("b", () -> "B");
    cache.get("a", () -> "A2");
    cache.get("c", () -> "C");

    assertThat(cache.containsKey("a")).isTrue();
    assertThat(cache.containsKey("b")).isFalse();
    assertThat(cache.containsKey("c")).isTrue();
  }

  @Test
  @DisplayName("厂商参数：百炼 / 智谱 / 硅基流动思考链开关与 Kimi / MiniMax 温度约束")
  void vendorParams() {
    VendorPresetLookup v = new VendorPresetLookup(vendors);
    assertThat(ChatClientFactory.byokExtraBody(v.get("dashscope"), "qwen3.8-flash", false))
        .containsEntry("enable_thinking", false);
    assertThat(ChatClientFactory.byokExtraBody(v.get("dashscope"), "qwen3.8-flash", true))
        .containsEntry("enable_thinking", true);
    for (String code : new String[] {"zhipu", "zhipu-coding"}) {
      assertThat(ChatClientFactory.byokExtraBody(v.get(code), "glm-5.4", false))
          .containsEntry("thinking", Map.of("type", "disabled"));
      assertThat(ChatClientFactory.byokExtraBody(v.get(code), "glm-5.4", true))
          .containsEntry("thinking", Map.of("type", "enabled"));
    }
    assertThat(ChatClientFactory.byokExtraBody(v.get("siliconflow"), "Qwen/Qwen3-14B", false))
        .containsEntry("enable_thinking", false);
    assertThat(ChatClientFactory.byokExtraBody(v.get("siliconflow"), "Qwen/Qwen3-14B", true))
        .containsEntry("enable_thinking", true);
    assertThat(ChatClientFactory.byokExtraBody(v.get("siliconflow"), "deepseek-ai/DeepSeek-V3.2",
        false)).isEmpty();
    assertThat(ChatClientFactory.byokExtraBody(v.get("deepseek"), "deepseek-flash", true)).isEmpty();

    assertThat(ChatClientFactory.byokTemperature(v.get("kimi"), 0.0)).isEqualTo(1.0);
    assertThat(ChatClientFactory.byokTemperature(v.get("kimi"), 0.2)).isEqualTo(1.0);
    assertThat(ChatClientFactory.byokTemperature(v.get("minimax"), 0.0))
        .isEqualTo(UserVendorCatalog.MINIMAX_TEMPERATURE_FLOOR);
    assertThat(ChatClientFactory.byokTemperature(v.get("minimax"), 0.2)).isEqualTo(0.2);
    assertThat(ChatClientFactory.byokTemperature(v.get("dashscope"), 0.0)).isEqualTo(0.0);
  }

  private record VendorPresetLookup(UserVendorCatalog catalog) {
    UserVendorCatalog.VendorPreset get(String code) {
      return catalog.requireVendor(code);
    }
  }

  private static final class MutableClock extends Clock {
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    void advance(Duration d) {
      now = now.plus(d);
    }

    @Override
    public ZoneId getZone() {
      return ZoneId.of("UTC");
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }
}
