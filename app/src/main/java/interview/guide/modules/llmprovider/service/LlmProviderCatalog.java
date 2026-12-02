package interview.guide.modules.llmprovider.service;

import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.config.LlmProviderProperties.ProviderConfig;
import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.model.LlmProviderEntity;
import interview.guide.modules.llmprovider.model.UserModelOverrideEntity;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.LlmProviderRepository;
import interview.guide.modules.llmprovider.repository.UserModelOverrideRepository;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class LlmProviderCatalog {
  private final LlmProviderProperties properties;
  private final LlmProviderRepository providerRepository;
  private final LlmGlobalSettingRepository settings;
  private final UserModelOverrideRepository overrides;
  private final ApiKeyEncryptionService encryptionService;

  public LlmProviderCatalog(LlmProviderProperties properties,
      LlmProviderRepository providerRepository, LlmGlobalSettingRepository settings,
      UserModelOverrideRepository overrides, ApiKeyEncryptionService encryptionService) {
    this.properties = properties;
    this.providerRepository = providerRepository;
    this.settings = settings;
    this.overrides = overrides;
    this.encryptionService = encryptionService;
  }

  public Optional<LlmGlobalSettingEntity> globalSettings() {
    return settings == null ? Optional.empty() : settings.findById(LlmGlobalSettingEntity.SINGLETON_ID);
  }

  public Optional<String> userOverride(Long userId, String modality) {
    return overrides == null ? Optional.empty() : overrides.findByUserIdAndModality(userId, modality)
        .map(UserModelOverrideEntity::getProviderId);
  }

  public boolean isProviderUsable(String providerId) {
    if (providerRepository == null) {
      return properties.getProviders().containsKey(providerId);
    }
    return providerRepository.findById(providerId).map(LlmProviderEntity::isEnabled).orElse(false);
  }

  public boolean isVisionProviderUsable(String providerId) {
    if (providerRepository == null) {
      ProviderConfig config = properties.getProviders().get(providerId);
      return config != null && Boolean.TRUE.equals(config.getSupportsVision());
    }
    return providerRepository.findById(providerId).filter(LlmProviderEntity::isEnabled)
        .map(LlmProviderEntity::isSupportsVision).orElse(false);
  }

  public ProviderSnapshot loadProviderOrThrow(String providerId) {
    if (providerRepository == null) {
      ProviderConfig config = properties.getProviders().get(providerId);
      if (config == null) {
        log.error("[LlmProviderRegistry] Provider config not found: {}", providerId);
        throw new IllegalArgumentException("Unknown LLM provider: " + providerId);
      }
      boolean supportsEmbedding = Boolean.TRUE.equals(config.getSupportsEmbedding())
          || (config.getEmbeddingModel() != null && !config.getEmbeddingModel().isBlank());
      return new ProviderSnapshot(providerId, config.getBaseUrl(), config.getApiKey(),
          config.getModel(), config.getEmbeddingModel(), config.getEmbeddingDimensions(),
          supportsEmbedding, Boolean.TRUE.equals(config.getSupportsVision()), config.getTemperature());
    }
    LlmProviderEntity entity = providerRepository.findById(providerId)
        .filter(LlmProviderEntity::isEnabled)
        .orElseThrow(() -> new IllegalArgumentException("Unknown LLM provider: " + providerId));
    return new ProviderSnapshot(entity.getId(), entity.getBaseUrl(),
        encryptionService.decrypt(entity.getApiKeyNonce(), entity.getApiKeyCiphertext()),
        entity.getModel(), entity.getEmbeddingModel(), entity.getEmbeddingDimensions(),
        entity.isSupportsEmbedding(), entity.isSupportsVision(), entity.getTemperature());
  }

  public record ProviderSnapshot(String id, String baseUrl, String apiKey, String model,
      String embeddingModel, Integer embeddingDimensions, boolean supportsEmbedding,
      boolean supportsVision, Double temperature) {
  }
}
