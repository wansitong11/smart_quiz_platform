package interview.guide.modules.knowledgebase.service;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.knowledgebase.model.RagScopeKind;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.service.scope.ResolvedScope;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;
import org.springframework.ai.document.Document;
import interview.guide.modules.knowledgebase.model.RagStreamEvent;

final class RagEvidenceService {
  private final OwnerScope ownerScope;
  private final KnowledgeBaseRepository repository;
  private final RagContextAssembler assembler;
  private final KnowledgeBaseQueryProperties properties;
  private final RagEvidenceReviewService reviewer;
  private final KnowledgeBaseCountService countService;
  private final KnowledgeBaseListService listService;

  RagEvidenceService(OwnerScope ownerScope, KnowledgeBaseRepository repository,
      RagContextAssembler assembler, KnowledgeBaseQueryProperties properties,
      RagEvidenceReviewService reviewer, KnowledgeBaseCountService countService,
      KnowledgeBaseListService listService) {
    this.ownerScope = ownerScope;
    this.repository = repository;
    this.assembler = assembler;
    this.properties = properties;
    this.reviewer = reviewer;
    this.countService = countService;
    this.listService = listService;
  }

  Map<Long, String> knowledgeBaseNames(List<Long> ids) {
    if (ids == null || ids.isEmpty()) return Map.of();
    List<String> names = listService.getKnowledgeBaseNames(ids);
    Map<Long, String> result = new HashMap<>();
    for (int index = 0; index < ids.size() && index < names.size(); index++) {
      result.put(ids.get(index), names.get(index));
    }
    return result;
  }

  List<RagStreamEvent.Source> sourceCitations(List<Document> docs, boolean citeSources) {
    if (!citeSources || docs == null || docs.isEmpty()) return List.of();
    Map<Long, Integer> hits = new LinkedHashMap<>();
    for (Document doc : docs) {
      Long id = RagRetriever.knowledgeBaseIdOf(doc);
      if (id != null) hits.merge(id, 1, Integer::sum);
    }
    if (hits.isEmpty()) return List.of();
    Map<Long, String> names = knowledgeBaseNames(List.copyOf(hits.keySet()));
    return hits.entrySet().stream().map(entry -> new RagStreamEvent.Source(
        entry.getKey(), names.getOrDefault(entry.getKey(), "未知资料"), entry.getValue())).toList();
  }

  List<RagStreamEvent.Source> sourceCitationsFromKbIds(List<Long> ids, boolean citeSources) {
    if (!citeSources || ids == null || ids.isEmpty()) return List.of();
    Map<Long, String> names = knowledgeBaseNames(ids);
    return ids.stream().distinct().map(id -> new RagStreamEvent.Source(
        id, names.getOrDefault(id, "未知资料"), 1)).toList();
  }

  void countHits(List<Long> ids, RagEvidenceSession session) {
    List<Long> newIds = session == null ? ids : session.newlyCounted(ids);
    if (!newIds.isEmpty()) countService.updateQuestionCounts(newIds);
  }

  List<Long> hitKnowledgeBaseIds(List<Document> docs) {
    if (docs == null || docs.isEmpty()) return List.of();
    Set<Long> ids = new LinkedHashSet<>();
    for (Document doc : docs) {
      Long id = RagRetriever.knowledgeBaseIdOf(doc);
      if (id != null) ids.add(id);
    }
    return List.copyOf(ids);
  }

  String reviewedSuffix(String answer, RagEvidenceSession session, boolean citeSources, String noResultResponse) {
    if (!citeSources || session.failed() || noResultResponse.equals(answer)) return "";
    authorize(session.originalScope(), session);
    var result = session.citations(answer);
    return result.warning() + renderSourcesBlock(result.sources());
  }

  String renderSourcesBlock(List<RagStreamEvent.Source> sources) {
    if (sources == null || sources.isEmpty()) return "";
    StringBuilder result = new StringBuilder("\n\n**出处**\n");
    for (RagStreamEvent.Source source : sources) {
      result.append("- 《").append(source.name()).append("》");
      if (source.segments() > 1) result.append("（").append(source.segments()).append(" 段）");
      result.append('\n');
    }
    return result.toString();
  }

  ResolvedScope authorize(ResolvedScope scope, RagEvidenceSession session) {
    if (scope == null && session == null) return null;
    if (session == null) {
      List<Long> accessible = repository.findAccessibleIdsByVectorStatus(
          ownerScope.effectiveOwnerId(), VectorStatus.COMPLETED);
      Set<Long> allowed = new LinkedHashSet<>(accessible);
      List<Long> ids = scope.kind() == RagScopeKind.ALL ? accessible
          : scope.knowledgeBaseIds().stream().filter(allowed::contains).toList();
      return new ResolvedScope(scope.kind(), ids, scope.description(), scope.unavailableCount());
    }
    List<Long> accessible = repository.findAccessibleIdsByVectorStatus(
        session.effectiveOwnerId(), VectorStatus.COMPLETED);
    Set<Long> allowed = new LinkedHashSet<>(accessible);
    ResolvedScope original = session.originalScope();
    if (original.kind() != RagScopeKind.ALL) allowed.retainAll(original.knowledgeBaseIds());
    List<Long> ids = scope.kind() == RagScopeKind.ALL ? accessible.stream().filter(allowed::contains).toList()
        : scope.knowledgeBaseIds().stream().filter(allowed::contains).toList();
    session.reauthorize(new LinkedHashSet<>(ids));
    return new ResolvedScope(scope.kind(), ids, scope.description(), scope.unavailableCount());
  }

  RagEvidenceSession session(ResolvedScope scope, String question) {
    if (!properties.getReview().isEnabled()) return null;
    var context = AiCallContextHolder.get();
    if (context == null) throw RagEvidenceSession.failure("PROVIDER：缺少问答计费上下文");
    Long owner = ownerScope.effectiveOwnerId();
    return new RagEvidenceSession(context.userId(), owner, owner == null && ownerScope.isAdmin(),
        scope, context, question);
  }

  RagContextAssembler.PreparedContext prepare(List<Document> docs, ResolvedScope scope,
      RagEvidenceSession session) {
    if (reviewer == null) throw RagEvidenceSession.failure("PROVIDER：复核服务未配置");
    synchronized (session) {
      ResolvedScope authorized = authorize(scope, session);
      var prepared = assembler.prepareEvidence(docs, new LinkedHashSet<>(authorized.knowledgeBaseIds()),
          properties.getReview().getMaxUnits(), properties.isSectionNeighborEnabled(), session.budgetSnapshot());
      return reviewer.review(session.effectiveQuestion(), prepared, session);
    }
  }

  RagContextAssembler.ContextResult assemble(List<Document> docs, ResolvedScope scope,
      RagEvidenceSession session) {
    if (session == null) return assemble(docs, authorize(scope, null));
    var prepared = prepare(docs, scope, session);
    List<Document> direct = prepared.blocks().stream().filter(RagContextAssembler.EvidenceBlock::direct)
        .map(RagContextAssembler.EvidenceBlock::document).toList();
    List<Document> neighbors = prepared.blocks().stream().filter(block -> !block.direct())
        .map(RagContextAssembler.EvidenceBlock::document).toList();
    return new RagContextAssembler.ContextResult(prepared.status(), prepared.text(), direct, neighbors,
        prepared.blocks().stream().map(RagContextAssembler.EvidenceBlock::kbId).distinct().toList(), prepared.tokens());
  }

  RagContextAssembler.ContextResult assemble(List<Document> docs, ResolvedScope scope) {
    return assembler.assemble(docs, scope == null ? Set.of() : new LinkedHashSet<>(scope.knowledgeBaseIds()));
  }
}
