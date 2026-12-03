package interview.guide.modules.knowledgebase.service;

import interview.guide.modules.knowledgebase.model.RagStreamEvent;
import interview.guide.modules.knowledgebase.service.scope.ResolvedScope;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

record AnswerRequest(ResolvedScope scope, Long sessionId, String provider, String systemPrompt,
    String userPrompt, Supplier<String> fallbackSystemPrompt, RagQueryTraceCollector collector,
    RagEvidenceSession evidence, Consumer<List<RagStreamEvent.Source>> sourcesConsumer,
    boolean appendSourcesToAnswer) {
}
