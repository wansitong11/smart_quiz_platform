package interview.guide.modules.knowledgebase.service;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.function.Function;
import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.log.ErrorLogSanitizer;
import interview.guide.modules.knowledgebase.metrics.RagMetrics;
import interview.guide.modules.knowledgebase.model.RagQueryTraceEntity;
import interview.guide.modules.knowledgebase.model.RagStreamEvent;
import interview.guide.modules.knowledgebase.service.tool.RagToolContextKeys;
import interview.guide.modules.knowledgebase.service.tool.RagKnowledgeSearchTool;
import interview.guide.modules.knowledgebase.service.tool.RagConversationHistoryTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SynchronousSink;

final class RagAnswerService {
  private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseQueryService.class);
  private static final int STREAM_PROBE_CHARS = 120;
  private final String noResultResponse;

  RagAnswerService(String noResultResponse) {
    this.noResultResponse = noResultResponse;
  }

  record Generation(Flux<String> answer, StringBuilder collected, AtomicBoolean hardFailed) {}

  Flux<String> appendSources(AnswerRequest request, Generation generation, boolean citeSources,
      RagEvidenceService evidenceService) {
    return generation.answer().concatWith(Flux.defer(() -> {
      if (generation.hardFailed().get() || request.evidence() != null && request.evidence().failed()
          || generation.collected().isEmpty() || noResultResponse.equals(generation.collected().toString())) {
        return Flux.empty();
      }
      boolean onlyHistoryTool = !request.collector().toolCalls().isEmpty()
          && request.collector().toolCalls().stream()
              .allMatch(call -> "get_conversation_history".equals(call.name()));
      if (onlyHistoryTool) return Flux.empty();
      if (request.evidence() != null) {
        if (!citeSources) return Flux.empty();
        evidenceService.authorize(request.scope(), request.evidence());
        var cited = request.evidence().citations(generation.collected().toString());
        if (request.sourcesConsumer() != null && !cited.sources().isEmpty()) {
          request.sourcesConsumer().accept(cited.sources());
        }
        String suffix = cited.warning()
            + (request.appendSourcesToAnswer() ? evidenceService.renderSourcesBlock(cited.sources()) : "");
        return suffix.isBlank() ? Flux.empty() : Flux.just(suffix);
      }
      Map<Long, Integer> counts = request.collector().directHitCounts();
      Map<Long, String> names = evidenceService.knowledgeBaseNames(List.copyOf(counts.keySet()));
      List<RagStreamEvent.Source> sources = !citeSources ? List.of()
          : counts.entrySet().stream().map(entry -> new RagStreamEvent.Source(
              entry.getKey(), names.getOrDefault(entry.getKey(), "未知资料"), entry.getValue())).toList();
      if (request.sourcesConsumer() != null) request.sourcesConsumer().accept(sources);
      if (!request.appendSourcesToAnswer() || sources.isEmpty()) return Flux.empty();
      return Flux.just(evidenceService.renderSourcesBlock(sources));
    }));
  }

  Generation streamAnswer(AnswerRequest request, boolean toolsEnabled, int preHits, long totalStart,
      LlmProviderRegistry registry, RagQuerySettlement settlement, RagMetrics metrics,
      RagKnowledgeSearchTool searchTool, RagConversationHistoryTool historyTool,
      Function<Throwable, String> describeFailure) {
    ChatClient client = toolsEnabled ? registry.getAgentChatClient(request.provider()) : registry.getPlainChatClient();
    ChatClient.ChatClientRequestSpec spec = client.prompt().system(request.systemPrompt()).user(request.userPrompt());
    if (request.sessionId() != null) {
      spec = spec.advisors(advisors -> advisors.param(ChatMemory.CONVERSATION_ID, String.valueOf(request.sessionId())));
    }
    if (toolsEnabled) {
      Map<String, Object> context = new HashMap<>();
      context.put(RagToolContextKeys.SESSION_ID, request.sessionId() == null ? 0L : request.sessionId());
      context.put(RagToolContextKeys.SCOPE, request.scope());
      context.put(RagToolContextKeys.COLLECTOR, request.collector());
      if (request.evidence() != null) context.put(RagToolContextKeys.EVIDENCE_SESSION, request.evidence());
      spec = spec.tools(searchTool, historyTool).toolContext(context);
    }
    Flux<String> response = spec.stream().content();
    log.info("开始工具化问答: scope={}, sessionId={}, toolsEnabled={}, 预检索片段={}",
        request.scope().kind(), request.sessionId(), toolsEnabled, preHits);
    long generationStart = System.nanoTime();
    StringBuilder collected = new StringBuilder();
    AtomicBoolean hardFailed = new AtomicBoolean(false);
    String fallbackSystemPrompt = request.fallbackSystemPrompt().get();
    Flux<String> answer = normalizeStreamOutput(response).handle((String chunk, SynchronousSink<String> sink) -> {
      if (request.evidence() != null && request.evidence().failed()) sink.error(RagEvidenceSession.failure("PROVIDER：工具复核失败"));
      else sink.next(chunk);
    }).doOnNext(collected::append).doOnComplete(() -> {
      if (request.evidence() != null && request.evidence().failed()) throw RagEvidenceSession.failure("PROVIDER：工具复核失败");
      boolean rejected = collected.isEmpty() || noResultResponse.equals(collected.toString());
      settlement.settle(request.collector(), rejected);
      String result = rejected ? "reject" : "success";
      metrics.recordRequest("stream", result);
      if (rejected) metrics.recordRefusal("no_hit");
      metrics.recordStageDuration("generate", result, System.nanoTime() - generationStart);
      metrics.recordStageDuration("total", result, System.nanoTime() - totalStart);
      log.info("工具化问答完成: sessionId={}, outcome={}, 工具调用={}",
          request.sessionId(), request.collector().outcome(), request.collector().toolCalls().size());
    }).onErrorResume(error -> {
      if (request.evidence() != null && (request.evidence().failed() || !collected.isEmpty())) {
        hardFailed.set(true);
        settlement.settle(request.collector(), true, RagQueryTraceEntity.OUTCOME_TOOL_ERROR);
        return Flux.just(request.evidence().failed()
            ? "\n\n【中断】资料相关性复核失败，本轮未展示出处，请稍后重试。" : describeFailure.apply(error));
      }
      log.warn("工具化问答流式失败，降级为无工具生成: sessionId={}, error={}", request.sessionId(),
          ErrorLogSanitizer.summarize(error), ErrorLogSanitizer.forLogging(error));
      return streamWithoutTools(fallbackSystemPrompt, request.userPrompt(), request.sessionId(),
          request.collector(), totalStart, registry, settlement, metrics).doOnNext(collected::append)
          .onErrorResume(retryError -> {
            hardFailed.set(true);
            log.error("无工具降级生成同样失败: sessionId={}, error={}", request.sessionId(),
                ErrorLogSanitizer.summarize(retryError), ErrorLogSanitizer.forLogging(retryError));
            settlement.settle(request.collector(), true, RagQueryTraceEntity.OUTCOME_TOOL_ERROR);
            metrics.recordRequest("stream", "error");
            metrics.recordStageDuration("total", "error", System.nanoTime() - totalStart);
            return Flux.just(describeFailure.apply(retryError));
          });
    });
    return new Generation(answer, collected, hardFailed);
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
