package interview.guide.common.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openai.errors.OpenAIIoException;
import interview.guide.common.ai.AiCallContextHolder.AiCallContext;
import interview.guide.common.exception.ErrorCode;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.beans.factory.ObjectProvider;

@DisplayName("视觉请求保护器 BYOK 熔断与并发隔离")
class VisionRequestGuardByokIsolationTest {

  private final ExecutorService callers = new ThreadPoolExecutor(
      2, 2, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(4));

  @AfterEach
  void tearDown() {
    AiCallContextHolder.clear();
    callers.shutdownNow();
  }

  @Test
  @DisplayName("用户 A 的 BYOK 连续传输失败不会打开平台共享熔断器")
  void byokFailuresDoNotTripPlatformCircuitBreaker() {
    VisionRequestGuardProperties properties = properties(2, 2);
    properties.setCircuitFailureThreshold(3);
    properties.setCircuitOpenDuration(Duration.ofMinutes(1));
    VisionRequestGuard guard = guard(properties);

    for (int i = 0; i < 5; i++) {
      assertThatThrownBy(() -> guard.executeByok(101L, () -> {
        throw new OpenAIIoException("byok upstream timeout");
      })).isInstanceOf(OpenAIIoException.class);
    }

    assertThat(guard.execute(() -> "platform-ok")).isEqualTo("platform-ok");
  }

  @Test
  @DisplayName("平台熔断器已 OPEN 时，用户 B 的 BYOK 识图仍正常执行")
  void platformCircuitOpenDoesNotAffectByokExecution() {
    VisionRequestGuardProperties properties = properties(2, 2);
    properties.setCircuitFailureThreshold(2);
    properties.setCircuitOpenDuration(Duration.ofMinutes(1));
    VisionRequestGuard guard = guard(properties);

    for (int i = 0; i < 2; i++) {
      assertThatThrownBy(() -> guard.execute(() -> {
        throw new OpenAIIoException("platform timeout");
      })).isInstanceOf(OpenAIIoException.class);
    }

    assertThatThrownBy(() -> guard.execute(() -> "blocked"))
        .isInstanceOf(VisionCircuitOpenException.class);
    assertThat(guard.executeByok(202L, () -> "byok-ok")).isEqualTo("byok-ok");
  }

  @Test
  @DisplayName("executeByok 仍按单用户 maxInFlight 限制并发")
  void executeByokEnforcesPerUserConcurrencyLimit() throws Exception {
    VisionRequestGuardProperties properties = properties(1, 0);
    properties.setAcquireTimeout(Duration.ofMillis(40));
    VisionRequestGuard guard = guard(properties);

    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);

    Future<String> running = callers.submit(() -> guard.executeByok(303L, () -> {
      started.countDown();
      await(release);
      return "first";
    }));
    assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();

    assertThatThrownBy(() -> guard.executeByok(303L, () -> "second-same-user"))
        .isInstanceOf(VisionRequestRejectedException.class);

    assertThat(guard.executeByok(404L, () -> "other-user-ok")).isEqualTo("other-user-ok");

    release.countDown();
    assertThat(running.get(1, TimeUnit.SECONDS)).isEqualTo("first");
  }

  @Test
  @DisplayName("StructuredOutputInvoker 在当前用户启用 VISION BYOK 时走 executeByok，否则走 execute")
  void structuredOutputInvokerRoutesByokVisionToExecuteByok() {
    VisionRequestGuard guard = mock(VisionRequestGuard.class);
    LlmProviderRegistry registry = mock(LlmProviderRegistry.class);
    when(guard.executeByok(eq(505L), any())).thenAnswer(inv -> {
      Supplier<?> supplier = inv.getArgument(1);
      return supplier.get();
    });
    when(guard.execute(any())).thenAnswer(inv -> {
      Supplier<?> supplier = inv.getArgument(0);
      return supplier.get();
    });

    ChatClient chatClient = mockJsonChatClient("{\"value\":\"ok\"}");
    StructuredOutputProperties props = new StructuredOutputProperties();
    props.setStructuredMaxAttempts(1);
    StructuredOutputInvoker invoker = new StructuredOutputInvoker(props, null, guard);
    invoker.setLlmProviderRegistry(registry);

    BeanOutputConverter<SamplePayload> converter = new BeanOutputConverter<>(SamplePayload.class);
    AiCallContextHolder.set(new AiCallContext(
        505L, AiFeature.PAPER_RECOGNIZE, "recognize", "req-v1", "op-v1", "SYNC"));

    when(registry.isCurrentUserUsingByok("VISION")).thenReturn(true);
    SamplePayload byokResult = invoker.invokeVisionOnceWithoutSchemaValidation(
        chatClient, "sys", "usr", List.of(), converter,
        ErrorCode.PAPER_RECOGNITION_FAILED, "识别失败：", "test-byok",
        LoggerFactory.getLogger(VisionRequestGuardByokIsolationTest.class));
    assertThat(byokResult.value()).isEqualTo("ok");
    verify(guard).executeByok(eq(505L), any());
    verify(guard, never()).execute(any());

    when(registry.isCurrentUserUsingByok("VISION")).thenReturn(false);
    SamplePayload platformResult = invoker.invokeVisionOnceWithoutSchemaValidation(
        chatClient, "sys", "usr", List.of(), converter,
        ErrorCode.PAPER_RECOGNITION_FAILED, "识别失败：", "test-platform",
        LoggerFactory.getLogger(VisionRequestGuardByokIsolationTest.class));
    assertThat(platformResult.value()).isEqualTo("ok");
    verify(guard).execute(any());
  }

  private record SamplePayload(String value) {
  }

  @SuppressWarnings("unchecked")
  private ChatClient mockJsonChatClient(String json) {
    ChatClient chatClient = mock(ChatClient.class);
    ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
    ChatClient.CallResponseSpec callSpec = mock(ChatClient.CallResponseSpec.class);
    when(chatClient.prompt()).thenReturn(requestSpec);
    when(requestSpec.system(anyString())).thenReturn(requestSpec);
    when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
    when(requestSpec.call()).thenReturn(callSpec);
    when(callSpec.content()).thenReturn(json);
    return chatClient;
  }

  private VisionRequestGuardProperties properties(int maxInFlight, int maxQueue) {
    VisionRequestGuardProperties properties = new VisionRequestGuardProperties();
    properties.setMaxInFlight(maxInFlight);
    properties.setMaxQueue(maxQueue);
    properties.setAcquireTimeout(Duration.ofSeconds(1));
    return properties;
  }

  @SuppressWarnings("unchecked")
  private VisionRequestGuard guard(VisionRequestGuardProperties properties) {
    ObjectProvider<MeterRegistry> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(null);
    return new VisionRequestGuard(properties, provider);
  }

  private void await(CountDownLatch latch) {
    try {
      latch.await(2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }
}
