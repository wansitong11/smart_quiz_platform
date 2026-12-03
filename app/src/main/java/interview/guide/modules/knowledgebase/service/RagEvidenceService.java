package interview.guide.modules.knowledgebase.service;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.knowledgebase.model.RagScopeKind;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.service.scope.ResolvedScope;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.ai.document.Document;

final class RagEvidenceService {
  private final OwnerScope ownerScope;
  private final KnowledgeBaseRepository repository;
  private final RagContextAssembler assembler;
  private final KnowledgeBaseQueryProperties properties;
  private final RagEvidenceReviewService reviewer;

  RagEvidenceService(OwnerScope ownerScope, KnowledgeBaseRepository repository,
      RagContextAssembler assembler, KnowledgeBaseQueryProperties properties,
      RagEvidenceReviewService reviewer) {
    this.ownerScope = ownerScope;
    this.repository = repository;
    this.assembler = assembler;
    this.properties = properties;
    this.reviewer = reviewer;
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
