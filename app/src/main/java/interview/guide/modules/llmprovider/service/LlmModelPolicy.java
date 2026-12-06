package interview.guide.modules.llmprovider.service;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.common.ai.AiUserTierResolver;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.model.UserModelOverrideEntity;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class LlmModelPolicy {
  private final LlmProviderProperties properties;
  private final LlmProviderCatalog catalog;
  private AiUserTierResolver tierResolver;

  public LlmModelPolicy(LlmProviderProperties properties, LlmProviderCatalog catalog) {
    this.properties = properties;
    this.catalog = catalog;
  }

  public void setAiUserTierResolver(AiUserTierResolver resolver) {
    this.tierResolver = resolver;
  }

  public String resolveProviderId(String providerId) {
    Long userId = currentUserId();
    if (userId != null && tierResolver != null && tierResolver.isFreeTier(userId)) {
      String freeProvider = properties.getTier().getFreeTextProvider();
      if (!isBlank(freeProvider) && catalog.isProviderUsable(freeProvider)) {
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
    return catalog.globalSettings()
        .map(LlmGlobalSettingEntity::getDefaultChatProviderId)
        .filter(id -> !isBlank(id)).orElse(properties.getDefaultProvider());
  }

  public String resolveDefaultEmbeddingProviderId() {
    return catalog.globalSettings()
        .map(LlmGlobalSettingEntity::getDefaultEmbeddingProviderId)
        .filter(id -> !isBlank(id))
        .orElseGet(() -> !isBlank(properties.getDefaultEmbeddingProvider())
            ? properties.getDefaultEmbeddingProvider() : properties.getDefaultProvider());
  }

  public String resolveDefaultVisionProviderId() {
    return catalog.globalSettings().map(LlmGlobalSettingEntity::getDefaultVisionProviderId)
        .filter(id -> !isBlank(id)).orElseGet(properties::getDefaultVisionProvider);
  }

  public String resolveChatProviderIdForCurrentUser() {
    return resolveChatProviderIdForUser(currentUserId());
  }

  public String resolveChatProviderIdForUser(Long userId) {
    if (userId != null && tierResolver != null && tierResolver.isFreeTier(userId)) {
      String freeProvider = properties.getTier().getFreeTextProvider();
      if (!isBlank(freeProvider) && catalog.isProviderUsable(freeProvider)) {
        return freeProvider;
      }
    }
    if (userId != null && tierResolver != null && tierResolver.isAuthorizedTier(userId)) {
      return resolveDefaultChatProviderId();
    }
    if (userId != null) {
      String override = catalog.userOverride(userId, UserModelOverrideEntity.TEXT)
          .filter(id -> !isBlank(id)).orElse(null);
      if (override != null) {
        if (catalog.isProviderUsable(override)) {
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
      if (!isBlank(freeProvider) && catalog.isVisionProviderUsable(freeProvider)) {
        return freeProvider;
      }
    }
    if (userId != null && tierResolver != null && tierResolver.isAuthorizedTier(userId)) {
      return resolveDefaultVisionProviderId();
    }
    if (userId != null) {
      String override = catalog.userOverride(userId, UserModelOverrideEntity.VISION)
          .filter(id -> !isBlank(id)).orElse(null);
      if (override != null) {
        if (catalog.isVisionProviderUsable(override)) {
          return override;
        }
        log.warn("用户 {} 的识图模型绑定 {} 不可用，回退全局默认", userId, override);
      }
    }
    if (!isBlank(explicitProviderId) && catalog.isVisionProviderUsable(explicitProviderId)) {
      return explicitProviderId;
    }
    return resolveDefaultVisionProviderId();
  }

  /**
   * 用户未启用自配模型时的平台兜底闸门：仅免费档受 allow_platform_fallback=false 约束，
   * 管理员 / 授权用户 / 系统任务（userId 为空）不受影响。
   */
  public void assertPlatformFallbackAllowed(Long userId) {
    if (userId == null || tierResolver == null || !tierResolver.isFreeTier(userId)) {
      return;
    }
    boolean allowed = catalog.globalSettings()
        .map(LlmGlobalSettingEntity::isAllowPlatformFallback).orElse(true);
    if (!allowed) {
      throw new BusinessException(ErrorCode.AI_BYOK_REQUIRED,
          "当前需先配置个人模型 API Key 才能使用该功能，请前往「设置 → 我的模型」填写");
    }
  }

  public Long currentUserId() {
    AiCallContextHolder.AiCallContext context = AiCallContextHolder.get();
    return context == null ? null : context.userId();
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
