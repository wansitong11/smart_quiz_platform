package interview.guide.common.ai;

import java.time.Duration;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Component;

@Component
public class LlmProviderRegistry {
  private final ChatClientProvider provider;

  public LlmProviderRegistry(ChatClientProvider provider) {
    this.provider = provider;
  }

  public void setAiUserTierResolver(AiUserTierResolver resolver) {
    provider.setAiUserTierResolver(resolver);
  }

  public record ShortTextOptions(Duration timeout, int maxOutputTokens) {
    public ShortTextOptions {
      if (timeout == null || timeout.isNegative() || timeout.isZero()
          || timeout.compareTo(Duration.ofSeconds(60)) > 0 || maxOutputTokens < 1) {
        throw new IllegalArgumentException("Invalid short text limits");
      }
    }
  }

  public ChatClient getChatClient(String providerId) { return provider.getChatClient(providerId); }
  public ChatClient getDefaultChatClient() { return provider.getDefaultChatClient(); }
  public ChatClient getPlainChatClient() { return provider.getPlainChatClient(); }
  public ChatClient getPlainReasoningChatClient() { return provider.getPlainReasoningChatClient(); }
  public ChatClient getChatClientOrDefault(String providerId) {
    return provider.getChatClientOrDefault(providerId);
  }
  public ChatClient getChatClientOrDefault(String providerId, ShortTextOptions limits) {
    return provider.getChatClientOrDefault(providerId, limits);
  }
  public ChatClient getPlainChatClient(String providerId) {
    return provider.getPlainChatClient(providerId);
  }
  public ChatClient getDefaultVisionChatClient() { return provider.getDefaultVisionChatClient(); }
  public String getDefaultVisionModelName() { return provider.getDefaultVisionModelName(); }
  public String getDefaultChatModelName() { return provider.getDefaultChatModelName(); }
  public String getDefaultChatProviderId() { return provider.getDefaultChatProviderId(); }
  public String getCurrentUserChatProviderId() { return provider.getCurrentUserChatProviderId(); }
  public String getCurrentUserChatModelName() { return provider.getCurrentUserChatModelName(); }
  public String getCurrentUserVisionProviderId() { return provider.getCurrentUserVisionProviderId(); }
  public String getCurrentUserVisionModelName() { return provider.getCurrentUserVisionModelName(); }
  public String getDefaultVisionProviderId() { return provider.getDefaultVisionProviderId(); }
  public String getDefaultEmbeddingModelName() { return provider.getDefaultEmbeddingModelName(); }
  public String getDefaultEmbeddingProviderId() { return provider.getDefaultEmbeddingProviderId(); }
  public ChatClient getVisionChatClientOrDefault(String providerId) {
    return provider.getVisionChatClientOrDefault(providerId);
  }
  public ChatClient getVoiceChatClient(String providerId) {
    return provider.getVoiceChatClient(providerId);
  }
  public ChatClient getAgentChatClient(String providerId) {
    return provider.getAgentChatClient(providerId);
  }
  public void reload() { provider.reload(); }
  public EmbeddingModel getEmbeddingModel(String providerId) {
    return provider.getEmbeddingModel(providerId);
  }
  public EmbeddingModel getDefaultEmbeddingModel() { return provider.getDefaultEmbeddingModel(); }
  public String resolveChatProviderIdForUser(Long userId) {
    return provider.resolveChatProviderIdForUser(userId);
  }
  public String resolveVisionProviderIdForUser(Long userId) {
    return provider.resolveVisionProviderIdForUser(userId);
  }
  public boolean isCurrentUserUsingByok(String modality) {
    return provider.isCurrentUserUsingByok(modality);
  }
  public boolean isUserUsingByok(Long userId, String modality) {
    return provider.isUserUsingByok(userId, modality);
  }
  static boolean supportsEmbeddingDimensionOverride(String model) {
    return ChatClientProvider.supportsEmbeddingDimensionOverride(model);
  }
}
