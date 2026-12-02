package interview.guide.modules.llmprovider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.common.ai.AiCallContextHolder.AiCallContext;
import interview.guide.common.ai.AiFeature;
import interview.guide.common.ai.AiUserTierResolver;
import interview.guide.common.ai.ChatClientProvider;
import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.LlmProviderRepository;
import interview.guide.modules.llmprovider.repository.UserModelOverrideRepository;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;

@DisplayName("客户端工厂 Spring 装配")
class ChatClientFactoryWiringTest {
  @Test
  @DisplayName("通过惰性门面注入档位解析器时只装配一个提供者")
  void connectsFacadeAndOptionalTierResolver() {
    try (var context = new AnnotationConfigApplicationContext(WiringConfiguration.class)) {
      assertThat(context.getBeansOfType(ChatClientProvider.class)).hasSize(1);
      assertThat(context.getBean(ChatClientProvider.class))
          .isSameAs(context.getBean(ChatClientFactory.class));
      LlmProviderRegistry registry = context.getBean(LlmProviderRegistry.class);
      AiCallContextHolder.set(new AiCallContext(7L, AiFeature.KB_QA, "test", "req", "op", "SYNC"));
      try {
        assertThat(registry.getCurrentUserChatProviderId()).isEqualTo("default-provider");
      } finally {
        AiCallContextHolder.clear();
      }
    }
  }

  @Configuration(proxyBeanMethods = false)
  @Import({ChatClientFactory.class, LlmProviderRegistry.class})
  static class WiringConfiguration {
    @Bean
    LlmProviderProperties properties() {
      LlmProviderProperties properties = new LlmProviderProperties();
      properties.setDefaultProvider("default-provider");
      return properties;
    }

    @Bean
    LlmProviderRepository providers() { return mock(LlmProviderRepository.class); }

    @Bean
    LlmGlobalSettingRepository settings() {
      LlmGlobalSettingRepository repository = mock(LlmGlobalSettingRepository.class);
      when(repository.findById(1L)).thenReturn(Optional.empty());
      return repository;
    }

    @Bean
    UserModelOverrideRepository overrides() { return mock(UserModelOverrideRepository.class); }

    @Bean
    ApiKeyEncryptionService encryption() { return mock(ApiKeyEncryptionService.class); }

    @Bean
    AiUserTierResolver tierResolver(@Lazy LlmProviderRegistry registry) {
      return new AiUserTierResolver() {
        @Override
        public boolean isFreeTier(Long userId) { return false; }

        @Override
        public boolean isAuthorizedTier(Long userId) {
          return "default-provider".equals(registry.getDefaultChatProviderId());
        }
      };
    }
  }
}
