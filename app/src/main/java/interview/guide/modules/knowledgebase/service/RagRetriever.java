package interview.guide.modules.knowledgebase.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;

@Slf4j
final class RagRetriever {
  private final int perKbQuota;
  private final boolean relevanceEnabled;
  private final double relevanceMinScore;
  private final double relevanceMaxScoreDrop;

  RagRetriever(KnowledgeBaseQueryProperties properties) {
    perKbQuota = Math.max(1, properties.getSearch().getPerKbQuota());
    relevanceEnabled = properties.getSearch().getRelevance().isEnabled();
    relevanceMinScore = properties.getSearch().getRelevance().getMinScore();
    relevanceMaxScoreDrop = properties.getSearch().getRelevance().getMaxScoreDrop();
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
