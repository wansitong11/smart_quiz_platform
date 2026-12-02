package interview.guide.modules.llmprovider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.config.LlmProviderProperties.ProviderConfig;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.DefaultChatClient.DefaultChatClientRequestSpec;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.SafeGuardAdvisor;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.model.tool.ToolCallingManager;

@DisplayName("客户端工厂构建回归")
class ChatClientFactorySmokeTest {
  @Test
  @DisplayName("七类客户端保持独立缓存与原有 Advisor 配方")
  void buildsAllClientVariants() {
    LlmProviderProperties properties = new LlmProviderProperties();
    ProviderConfig config = new ProviderConfig();
    config.setBaseUrl("http://localhost:1234/v1");
    config.setApiKey("test-key");
    config.setModel("test-model");
    config.setEmbeddingModel("text-embedding-v3");
    config.setSupportsEmbedding(true);
    config.setSupportsVision(true);
    properties.setProviders(Map.of("test", config));
    properties.setDefaultProvider("test");
    properties.setDefaultVisionProvider("test");
    properties.getAdvisors().setMessageChatMemoryEnabled(true);
    properties.getAdvisors().setSimpleLoggerEnabled(true);
    ChatClientFactory factory = new ChatClientFactory(properties, null, null, null, null,
        mock(ToolCallingManager.class), null, null, mock(ChatMemory.class), null);
    LlmProviderRegistry registry = new LlmProviderRegistry(factory);

    ChatClient chat = registry.getChatClient("test");
    ChatClient plain = registry.getPlainChatClient();
    ChatClient reasoning = registry.getPlainReasoningChatClient();
    ChatClient vision = registry.getDefaultVisionChatClient();
    ChatClient voice = registry.getVoiceChatClient("test");
    ChatClient agent = registry.getAgentChatClient("test");

    assertThat(List.of(chat, plain, reasoning, vision, voice, agent)).doesNotHaveDuplicates();
    assertThat(registry.getDefaultEmbeddingModel()).isSameAs(registry.getDefaultEmbeddingModel());
    assertThat(registry.getChatClient("test")).isSameAs(chat);
    assertThat(registry.getPlainChatClient()).isSameAs(plain);
    assertThat(registry.getPlainReasoningChatClient()).isSameAs(reasoning);
    assertThat(registry.getDefaultVisionChatClient()).isSameAs(vision);
    assertThat(registry.getVoiceChatClient("test")).isSameAs(voice);
    assertThat(registry.getAgentChatClient("test")).isSameAs(agent);
    assertThat(advisorTypes(chat)).containsExactly(ToolCallingAdvisor.class,
        MessageChatMemoryAdvisor.class, SimpleLoggerAdvisor.class, SafeGuardAdvisor.class);
    assertThat(advisorTypes(plain)).containsExactly(SafeGuardAdvisor.class);
    assertThat(advisorTypes(reasoning)).containsExactly(SafeGuardAdvisor.class);
    assertThat(advisorTypes(vision)).isEmpty();
    assertThat(advisorTypes(voice)).containsExactly(ToolCallingAdvisor.class, SafeGuardAdvisor.class);
    assertThat(advisorTypes(agent)).containsExactly(ToolCallingAdvisor.class,
        MessageChatMemoryAdvisor.class, SafeGuardAdvisor.class);
    registry.reload();
    assertThat(registry.getChatClient("test")).isNotSameAs(chat);
  }

  private List<Class<?>> advisorTypes(ChatClient client) {
    return ((DefaultChatClientRequestSpec) client.prompt()).getAdvisors().stream()
        .<Class<?>>map(Object::getClass).toList();
  }
}
