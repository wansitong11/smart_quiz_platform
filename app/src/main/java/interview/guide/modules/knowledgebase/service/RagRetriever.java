package interview.guide.modules.knowledgebase.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.log.ErrorLogSanitizer;
import interview.guide.modules.knowledgebase.metrics.RagMetrics;
import interview.guide.modules.knowledgebase.service.scope.ResolvedScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.document.Document;

final class RagRetriever {
  private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseQueryService.class);
  private final int perKbQuota;
  private final boolean relevanceEnabled;
  private final double relevanceMinScore;
  private final double relevanceMaxScoreDrop;
  private final boolean rewriteEnabled;
  private final boolean mergeOriginalQuery;
  private final int shortQueryLength;
  private final int topkShort;
  private final int topkMedium;
  private final int topkLong;
  private final double minScoreShort;
  private final double minScoreDefault;
  private final int candidateMultiplier;
  private final KnowledgeBaseVectorService vectors;
  private final RagMetrics metrics;
  private final LlmProviderRegistry registry;
  private final RagPromptRenderer prompts;
  private final RagEvidenceService evidence;

  RagRetriever(KnowledgeBaseQueryProperties properties, KnowledgeBaseVectorService vectors,
      RagMetrics metrics, LlmProviderRegistry registry, RagPromptRenderer prompts,
      RagEvidenceService evidence) {
    rewriteEnabled = properties.getRewrite().isEnabled();
    mergeOriginalQuery = properties.getSearch().isMergeOriginalQuery();
    shortQueryLength = properties.getSearch().getShortQueryLength();
    topkShort = properties.getSearch().getTopkShort();
    topkMedium = properties.getSearch().getTopkMedium();
    topkLong = properties.getSearch().getTopkLong();
    minScoreShort = properties.getSearch().getMinScoreShort();
    minScoreDefault = properties.getSearch().getMinScoreDefault();
    candidateMultiplier = Math.max(1, properties.getSearch().getCandidateMultiplier());
    this.vectors = vectors;
    this.metrics = metrics;
    this.registry = registry;
    this.prompts = prompts;
    this.evidence = evidence;
    perKbQuota = Math.max(1, properties.getSearch().getPerKbQuota());
    relevanceEnabled = properties.getSearch().getRelevance().isEnabled();
    relevanceMinScore = properties.getSearch().getRelevance().getMinScore();
    relevanceMaxScoreDrop = properties.getSearch().getRelevance().getMaxScoreDrop();
  }

  record SearchParams(int topK, double minScore) {}
  record QueryContext(String originalQuestion, List<String> candidateQueries, SearchParams searchParams,
      long rewriteDurationMs) {}

  QueryContext buildQueryContext(String question, List<Message> history) {
    String normalized = question == null ? "" : question.trim();
    long start = System.nanoTime();
    String rewritten = rewriteQuestion(normalized, history);
    long duration = (System.nanoTime() - start) / 1_000_000;
    Set<String> candidates = new LinkedHashSet<>();
    candidates.add(rewritten);
    candidates.add(normalized);
    return new QueryContext(normalized, new ArrayList<>(candidates), resolveSearchParams(normalized), duration);
  }

  SearchParams resolveSearchParams(String question) {
    int length = question.replaceAll("\\s+", "").length();
    if (length <= shortQueryLength) return new SearchParams(topkShort, minScoreShort);
    if (length <= 12) return new SearchParams(topkMedium, minScoreDefault);
    return new SearchParams(topkLong, minScoreDefault);
  }

  private String rewriteQuestion(String question, List<Message> history) {
    if (!rewriteEnabled) {
      metrics.recordRewriteFallback("disabled");
      return question;
    }
    if (question.isBlank()) {
      metrics.recordRewriteFallback("blank");
      return question;
    }
    try {
      String rewritten = registry.getPlainChatClient().prompt().user(prompts.rewrite(question, formatHistory(history)))
          .call().content();
      if (rewritten == null || rewritten.isBlank()) return question;
      String normalized = rewritten.trim();
      if (normalized.equals(question)) metrics.recordRewriteFallback("unchanged");
      log.info("Query rewrite 完成: originLength={}, rewrittenLength={}, changed={}, historySize={}",
          question.length(), normalized.length(), !normalized.equals(question), history.size());
      return normalized;
    } catch (Exception exception) {
      metrics.recordRewriteFallback("error");
      log.warn("Query rewrite 失败，使用原问题继续检索: {}",
          ErrorLogSanitizer.summarize(exception), ErrorLogSanitizer.forLogging(exception));
      return question;
    }
  }

  private String formatHistory(List<Message> history) {
    if (history == null || history.isEmpty()) return "";
    StringBuilder result = new StringBuilder();
    for (Message message : history) {
      if (message instanceof UserMessage) result.append("用户: ").append(message.getText()).append("\n");
      else if (message instanceof AssistantMessage) {
        String text = message.getText();
        if (text.length() > 200) text = text.substring(0, 200) + "...";
        result.append("助手: ").append(text).append("\n");
      }
    }
    return result.toString().trim();
  }

  List<Document> retrieve(QueryContext context, ResolvedScope scope, List<String> attempted,
      RagEvidenceSession session) {
    scope = evidence.authorize(scope, session);
    if (scope == null || scope.knowledgeBaseIds().isEmpty()) return List.of();
    List<String> candidates = context.candidateQueries();
    if (mergeOriginalQuery && candidates.size() > 1
        && !candidates.get(0).equals(candidates.get(1))) return retrieveAndMerge(context, scope, attempted);
    int topK = context.searchParams().topK();
    int poolSize = topK * candidateMultiplier;
    for (int index = 0; index < candidates.size(); index++) {
      String query = candidates.get(index);
      if (query.isBlank()) continue;
      if (attempted != null) attempted.add(query);
      long start = System.nanoTime();
      List<Document> docs = vectors.similaritySearch(query, scope.knowledgeBaseIds(), poolSize,
          context.searchParams().minScore());
      Set<Long> allowed = new LinkedHashSet<>(scope.knowledgeBaseIds());
      docs = selectCandidateDocuments(docs.stream().filter(doc -> allowed.contains(knowledgeBaseIdOf(doc))).toList(), topK);
      long duration = (System.nanoTime() - start) / 1_000_000;
      log.info("RAG 检索完成: scope={}, kbCount={}, questionLength={}, queryVariant={}, poolSize={}, hits={}, durationMs={}",
          scope.kind(), scope.knowledgeBaseIds().size(), query.length(), index == 0 ? "rewritten" : "original",
          poolSize, docs.size(), duration);
      if (!docs.isEmpty()) {
        metrics.recordRetrievalHits("single", docs.size());
        return docs;
      }
    }
    return List.of();
  }

  private List<Document> retrieveAndMerge(QueryContext context, ResolvedScope scope, List<String> attempted) {
    Map<String, Document> merged = new LinkedHashMap<>();
    int topK = context.searchParams().topK();
    int poolSize = topK * candidateMultiplier;
    int rewrittenHits = 0;
    int originalHits = 0;
    int invalidScoreHits = 0;
    for (int index = 0; index < 2; index++) {
      String query = context.candidateQueries().get(index);
      if (query.isBlank()) continue;
      if (attempted != null) attempted.add(query);
      List<Document> docs = vectors.similaritySearch(query, scope.knowledgeBaseIds(), poolSize,
          context.searchParams().minScore());
      Set<Long> allowed = new LinkedHashSet<>(scope.knowledgeBaseIds());
      docs = docs.stream().filter(doc -> allowed.contains(knowledgeBaseIdOf(doc))).toList();
      if (index == 0) rewrittenHits = docs.size(); else originalHits = docs.size();
      for (Document doc : docs) {
        if (relevanceEnabled && !hasValidRelevanceScore(doc)) {
          invalidScoreHits++;
          continue;
        }
        merged.merge(doc.getId(), doc, RagRetriever::higherScore);
      }
    }
    List<Document> sorted = merged.values().stream().sorted(RagRetriever::scoreDescendingNullsLast)
        .collect(Collectors.toList());
    List<Document> result = selectCandidateDocuments(sorted, topK);
    log.info("RAG 双路融合完成: kbCount={}, rewrittenHits={}, originalHits={}, dedupedHits={}, finalHits={}, topK={}, invalidScoreHits={}",
        scope.knowledgeBaseIds().size(), rewrittenHits, originalHits, merged.size(), result.size(), topK, invalidScoreHits);
    metrics.recordRetrievalHits("rewritten", rewrittenHits);
    metrics.recordRetrievalHits("original", originalHits);
    metrics.recordRetrievalHits("merged", result.size());
    return result;
  }

  private static Document higherScore(Document existing, Document incoming) {
    Double existingScore = existing.getScore();
    Double incomingScore = incoming.getScore();
    if (incomingScore == null) return existing;
    if (existingScore == null || incomingScore > existingScore) return incoming;
    return existing;
  }

  List<Document> filterRelevantCandidates(List<Document> candidates) {
    if (candidates == null || candidates.isEmpty()) return List.of();
    if (!relevanceEnabled) return candidates;
    List<Document> valid = candidates.stream().filter(RagRetriever::hasValidRelevanceScore)
        .sorted(RagRetriever::scoreDescendingNullsLast).toList();
    Double topScore = valid.isEmpty() ? null : valid.getFirst().getScore();
    Double effectiveMinScore = topScore == null ? null
        : Math.max(relevanceMinScore, topScore - relevanceMaxScoreDrop);
    List<Document> passed = effectiveMinScore == null ? List.of() : valid.stream()
        .filter(document -> document.getScore() >= effectiveMinScore).toList();
    log.info("RAG 相关性筛选: enabled=true, candidates={}, invalidScores={}, topScore={}, "
            + "effectiveMinScore={}, passed={}, rejected={}",
        candidates.size(), candidates.size() - valid.size(), topScore, effectiveMinScore,
        passed.size(), candidates.size() - passed.size());
    return passed;
  }

  List<Document> selectCandidateDocuments(List<Document> candidates, int topK) {
    return balanceByKnowledgeBase(filterRelevantCandidates(candidates), topK);
  }

  List<Document> balanceByKnowledgeBase(List<Document> candidates, int topK) {
    if (candidates == null || candidates.isEmpty() || candidates.size() <= topK) {
      return candidates == null ? List.of() : candidates;
    }
    Map<Long, List<Document>> byKnowledgeBase = new LinkedHashMap<>();
    for (Document document : candidates) {
      Long id = knowledgeBaseIdOf(document);
      if (id != null) byKnowledgeBase.computeIfAbsent(id, key -> new ArrayList<>()).add(document);
    }
    if (byKnowledgeBase.size() <= 1) return candidates.stream().limit(topK).toList();
    List<Document> picked = new ArrayList<>();
    Set<String> pickedIds = new LinkedHashSet<>();
    for (List<Document> documents : byKnowledgeBase.values()) {
      for (int index = 0; index < Math.min(perKbQuota, documents.size()) && picked.size() < topK; index++) {
        Document document = documents.get(index);
        if (pickedIds.add(document.getId())) picked.add(document);
      }
    }
    for (Document document : candidates) {
      if (picked.size() >= topK) break;
      if (pickedIds.add(document.getId())) picked.add(document);
    }
    return picked.stream().sorted(RagRetriever::scoreDescendingNullsLast).limit(topK).toList();
  }

  static boolean hasValidRelevanceScore(Document document) {
    if (document == null || document.getScore() == null) return false;
    double score = document.getScore();
    return Double.isFinite(score) && score >= 0 && score <= 1;
  }

  static int scoreDescendingNullsLast(Document first, Document second) {
    Double firstScore = first.getScore();
    Double secondScore = second.getScore();
    if (firstScore == null && secondScore == null) return 0;
    if (firstScore == null) return 1;
    if (secondScore == null) return -1;
    return Double.compare(secondScore, firstScore);
  }

  static Long knowledgeBaseIdOf(Document document) {
    if (document == null || document.getMetadata() == null) return null;
    Object raw = document.getMetadata().get("kb_id");
    if (raw == null) return null;
    if (raw instanceof Number number) return number.longValue();
    try {
      return Long.parseLong(raw.toString().trim());
    } catch (NumberFormatException exception) {
      return null;
    }
  }
}
