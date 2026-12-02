package interview.guide.common.ai;

import interview.guide.common.ai.LlmProviderRegistry.ShortTextOptions;
import java.util.Locale;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.embedding.EmbeddingModel;

public interface ChatClientProvider {
  void setAiUserTierResolver(AiUserTierResolver resolver);
  ChatClient getChatClient(String providerId);
  ChatClient getDefaultChatClient();
  ChatClient getPlainChatClient();
  ChatClient getPlainReasoningChatClient();
  ChatClient getChatClientOrDefault(String providerId);
  ChatClient getChatClientOrDefault(String providerId, ShortTextOptions limits);
  ChatClient getPlainChatClient(String providerId);
  ChatClient getDefaultVisionChatClient();
  String getDefaultVisionModelName();
  String getDefaultChatModelName();
  String getDefaultChatProviderId();
  String getCurrentUserChatProviderId();
  String getCurrentUserChatModelName();
  String getCurrentUserVisionProviderId();
  String getCurrentUserVisionModelName();
  String getDefaultVisionProviderId();
  String getDefaultEmbeddingModelName();
  String getDefaultEmbeddingProviderId();
  ChatClient getVisionChatClientOrDefault(String providerId);
  ChatClient getVoiceChatClient(String providerId);
  ChatClient getAgentChatClient(String providerId);
  void reload();
  EmbeddingModel getEmbeddingModel(String providerId);
  EmbeddingModel getDefaultEmbeddingModel();
  String resolveChatProviderIdForUser(Long userId);
  String resolveVisionProviderIdForUser(Long userId);

  static boolean supportsEmbeddingDimensionOverride(String model) {
    String normalized = model == null ? "" : model.trim().toLowerCase(Locale.ROOT);
    return !(normalized.contains("bge-m3") || normalized.contains("bge-large")
        || normalized.contains("bce-embedding"));
  }
}
