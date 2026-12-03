package interview.guide.modules.knowledgebase.service;

import java.util.concurrent.atomic.AtomicBoolean;
import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.modules.knowledgebase.metrics.RagMetrics;
import interview.guide.modules.knowledgebase.model.RagQueryTraceEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

final class RagAnswerService {
  private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseQueryService.class);
  private static final int STREAM_PROBE_CHARS = 120;
  private final String noResultResponse;

  RagAnswerService(String noResultResponse) {
    this.noResultResponse = noResultResponse;
  }

  Flux<String> streamWithoutTools(String systemPrompt, String userPrompt, Long sessionId,
      RagQueryTraceCollector collector, long totalStart, LlmProviderRegistry registry,
      RagQuerySettlement settlement, RagMetrics metrics) {
    collector.markIntent(RagQueryTraceEntity.INTENT_FALLBACK);
    ChatClient.ChatClientRequestSpec spec = registry.getAgentChatClient(null).prompt()
        .system(systemPrompt).user(userPrompt);
    if (sessionId != null) {
      spec = spec.advisors(advisors -> advisors.param(ChatMemory.CONVERSATION_ID, String.valueOf(sessionId)));
    }
    StringBuilder collected = new StringBuilder();
    long generationStart = System.nanoTime();
    return normalizeStreamOutput(spec.stream().content()).doOnNext(collected::append).doOnComplete(() -> {
      boolean rejected = collected.isEmpty() || noResultResponse.equals(collected.toString());
      settlement.settle(collector, rejected);
      String result = rejected ? "reject" : "success";
      metrics.recordRequest("stream", result);
      if (rejected) metrics.recordRefusal("no_hit");
      metrics.recordStageDuration("generate", result, System.nanoTime() - generationStart);
      metrics.recordStageDuration("total", result, System.nanoTime() - totalStart);
      log.info("无工具降级生成完成: sessionId={}, outcome={}, 长度={}",
          sessionId, collector.outcome(), collected.length());
    });
  }

  String normalizeAnswer(String answer) {
    if (answer == null || answer.isBlank()) return noResultResponse;
    String normalized = answer.trim();
    return isNoResultLike(normalized) ? noResultResponse : normalized;
  }

  private boolean isNoResultLike(String text) {
    return text.contains("没有找到相关信息")
        || text.contains("未检索到相关信息")
        || text.contains("信息不足")
        || text.contains("超出知识库范围")
        || text.contains("无法根据提供内容回答");
  }

  Flux<String> normalizeStreamOutput(Flux<String> rawFlux) {
    return Flux.create(sink -> {
      StringBuilder probeBuffer = new StringBuilder();
      AtomicBoolean passthrough = new AtomicBoolean(false);
      AtomicBoolean completed = new AtomicBoolean(false);
      final Disposable[] disposableRef = new Disposable[1];
      disposableRef[0] = rawFlux.subscribe(chunk -> {
        if (completed.get() || sink.isCancelled()) return;
        if (passthrough.get()) {
          sink.next(chunk);
          return;
        }
        probeBuffer.append(chunk);
        String probeText = probeBuffer.toString();
        if (isNoResultLike(probeText)) {
          completed.set(true);
          sink.next(noResultResponse);
          sink.complete();
          if (disposableRef[0] != null) disposableRef[0].dispose();
          return;
        }
        if (probeBuffer.length() >= STREAM_PROBE_CHARS) {
          passthrough.set(true);
          sink.next(probeText);
          probeBuffer.setLength(0);
        }
      }, sink::error, () -> {
        if (completed.get() || sink.isCancelled()) return;
        if (!passthrough.get()) sink.next(normalizeAnswer(probeBuffer.toString()));
        sink.complete();
      });
      sink.onCancel(() -> {
        if (disposableRef[0] != null) disposableRef[0].dispose();
      });
    });
  }
}
