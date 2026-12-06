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

  /** 当前调用上下文的用户该模态（TEXT / VISION）是否走自配模型；供计费与熔断隔离复用。 */
  default boolean isCurrentUserUsingByok(String modality) {
    return false;
  }

  /** 指定用户该模态（TEXT / VISION）是否走自配模型。 */
  default boolean isUserUsingByok(Long userId, String modality) {
    return false;
  }

  static boolean supportsEmbeddingDimensionOverride(String model) {
    String normalized = model == null ? "" : model.trim().toLowerCase(Locale.ROOT);
    return !(normalized.contains("bge-m3") || normalized.contains("bge-large")
        || normalized.contains("bce-embedding"));
  }
}
