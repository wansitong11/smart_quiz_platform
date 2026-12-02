package interview.guide.modules.llmprovider.service;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.common.ai.AiUserTierResolver;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.config.LlmProviderProperties.ProviderConfig;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.model.LlmProviderEntity;
import interview.guide.modules.llmprovider.model.UserModelOverrideEntity;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.LlmProviderRepository;
import interview.guide.modules.llmprovider.repository.UserModelOverrideRepository;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class LlmModelPolicy {
  private final LlmProviderProperties properties;
  private final LlmProviderRepository providers;
  private final LlmGlobalSettingRepository settings;
  private final UserModelOverrideRepository overrides;
  private final LlmProviderCatalog catalog;
  private AiUserTierResolver tierResolver;

  public LlmModelPolicy(LlmProviderProperties properties, LlmProviderRepository providers,
      LlmGlobalSettingRepository settings, UserModelOverrideRepository overrides,
      LlmProviderCatalog catalog) {
    this.properties = properties;
    this.providers = providers;
    this.settings = settings;
    this.overrides = overrides;
    this.catalog = catalog;
  }

  public void setAiUserTierResolver(AiUserTierResolver resolver) {
    this.tierResolver = resolver;
  }

  public String resolveProviderId(String providerId) {
    Long userId = currentUserId();
    if (userId != null && tierResolver != null && tierResolver.isFreeTier(userId)) {
      String freeProvider = properties.getTier().getFreeTextProvider();
      if (!isBlank(freeProvider) && isProviderUsable(freeProvider)) {
        return freeProvider;
      }
    }
    if (userId != null && tierResolver != null && tierResolver.isAuthorizedTier(userId)) {
      return resolveDefaultChatProviderId();
    }
    if (providerId == null || providerId.isBlank() || "default".equalsIgnoreCase(providerId.trim())) {
      return resolveChatProviderIdForCurrentUser();
    }
    return providerId;
  }

  public String resolveDefaultChatProviderId() {
    if (settings == null) {
      return properties.getDefaultProvider();
    }
    return settings.findById(LlmGlobalSettingEntity.SINGLETON_ID)
        .map(LlmGlobalSettingEntity::getDefaultChatProviderId)
        .filter(id -> !isBlank(id)).orElse(properties.getDefaultProvider());
  }

  public String resolveDefaultEmbeddingProviderId() {
    if (settings == null) {
      return !isBlank(properties.getDefaultEmbeddingProvider())
          ? properties.getDefaultEmbeddingProvider() : properties.getDefaultProvider();
    }
    return settings.findById(LlmGlobalSettingEntity.SINGLETON_ID)
        .map(LlmGlobalSettingEntity::getDefaultEmbeddingProviderId)
        .filter(id -> !isBlank(id))
        .orElseGet(() -> !isBlank(properties.getDefaultEmbeddingProvider())
            ? properties.getDefaultEmbeddingProvider() : properties.getDefaultProvider());
  }

  public String resolveDefaultVisionProviderId() {
    if (settings != null) {
      String fromDb = settings.findById(LlmGlobalSettingEntity.SINGLETON_ID)
          .map(LlmGlobalSettingEntity::getDefaultVisionProviderId)
          .filter(id -> !isBlank(id)).orElse(null);
      if (!isBlank(fromDb)) {
        return fromDb;
      }
    }
    return properties.getDefaultVisionProvider();
  }

  public String resolveChatProviderIdForCurrentUser() {
    return resolveChatProviderIdForUser(currentUserId());
  }

  public String resolveChatProviderIdForUser(Long userId) {
    if (userId != null && tierResolver != null && tierResolver.isFreeTier(userId)) {
      String freeProvider = properties.getTier().getFreeTextProvider();
      if (!isBlank(freeProvider) && isProviderUsable(freeProvider)) {
        return freeProvider;
      }
    }
    if (userId != null && tierResolver != null && tierResolver.isAuthorizedTier(userId)) {
      return resolveDefaultChatProviderId();
    }
    if (userId != null && overrides != null) {
      String override = overrides.findByUserIdAndModality(userId, UserModelOverrideEntity.TEXT)
          .map(UserModelOverrideEntity::getProviderId).filter(id -> !isBlank(id)).orElse(null);
      if (override != null) {
        if (isProviderUsable(override)) {
          return override;
        }
        log.warn("用户 {} 的文字模型绑定 {} 不可用，回退全局默认", userId, override);
      }
    }
    return resolveDefaultChatProviderId();
  }

  public String resolveVisionProviderIdForCurrentUser() {
    return resolveVisionProviderIdForUser(currentUserId());
  }

  public String resolveVisionProviderIdForCurrentUser(String explicitProviderId) {
    return resolveVisionProviderIdForUser(currentUserId(), explicitProviderId);
  }

  public String resolveVisionProviderIdForUser(Long userId) {
    return resolveVisionProviderIdForUser(userId, null);
  }

  private String resolveVisionProviderIdForUser(Long userId, String explicitProviderId) {
    if (userId != null && tierResolver != null && tierResolver.isFreeTier(userId)) {
      String freeProvider = properties.getTier().getFreeVisionProvider();
      if (!isBlank(freeProvider) && isVisionProviderUsable(freeProvider)) {
        return freeProvider;
      }
    }
    if (userId != null && tierResolver != null && tierResolver.isAuthorizedTier(userId)) {
      return resolveDefaultVisionProviderId();
    }
    if (userId != null && overrides != null) {
      String override = overrides.findByUserIdAndModality(userId, UserModelOverrideEntity.VISION)
          .map(UserModelOverrideEntity::getProviderId).filter(id -> !isBlank(id)).orElse(null);
      if (override != null) {
        if (isVisionProviderUsable(override)) {
          return override;
        }
        log.warn("用户 {} 的识图模型绑定 {} 不可用，回退全局默认", userId, override);
      }
    }
    if (!isBlank(explicitProviderId) && isVisionProviderUsable(explicitProviderId)) {
      return explicitProviderId;
    }
    return resolveDefaultVisionProviderId();
  }

  private Long currentUserId() {
    AiCallContextHolder.AiCallContext context = AiCallContextHolder.get();
    return context == null ? null : context.userId();
  }

  private boolean isProviderUsable(String providerId) {
    if (providers == null) {
      return properties.getProviders().containsKey(providerId);
    }
    return providers.findById(providerId).map(LlmProviderEntity::isEnabled).orElse(false);
  }

  private boolean isVisionProviderUsable(String providerId) {
    if (providers == null) {
      ProviderConfig config = properties.getProviders().get(providerId);
      return config != null && Boolean.TRUE.equals(config.getSupportsVision());
    }
    return providers.findById(providerId).filter(LlmProviderEntity::isEnabled)
        .map(LlmProviderEntity::isSupportsVision).orElse(false);
  }

  public void assertVisionCapable(String providerId) {
    LlmProviderCatalog.ProviderSnapshot snapshot;
    try {
      snapshot = catalog.loadProviderOrThrow(providerId);
    } catch (IllegalArgumentException exception) {
      throw new BusinessException(ErrorCode.VISION_PROVIDER_NOT_CONFIGURED,
          "识图 Provider '" + providerId + "' 不存在或已禁用，请在「设置 → 模型 Provider」中检查");
    }
    if (!snapshot.supportsVision()) {
      throw new BusinessException(ErrorCode.VISION_PROVIDER_NOT_CONFIGURED,
          "Provider '" + providerId + "' 的模型 '" + snapshot.model()
              + "' 未标记为支持图片输入，请更换为视觉模型并勾选「支持图片输入」");
    }
  }

  private boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
