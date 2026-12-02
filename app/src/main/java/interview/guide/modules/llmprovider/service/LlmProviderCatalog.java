package interview.guide.modules.llmprovider.service;

import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.config.LlmProviderProperties.ProviderConfig;
import interview.guide.modules.llmprovider.model.LlmProviderEntity;
import interview.guide.modules.llmprovider.repository.LlmProviderRepository;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class LlmProviderCatalog {
  private final LlmProviderProperties properties;
  private final LlmProviderRepository providerRepository;
  private final ApiKeyEncryptionService encryptionService;

  public LlmProviderCatalog(LlmProviderProperties properties,
      LlmProviderRepository providerRepository, ApiKeyEncryptionService encryptionService) {
    this.properties = properties;
    this.providerRepository = providerRepository;
    this.encryptionService = encryptionService;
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
