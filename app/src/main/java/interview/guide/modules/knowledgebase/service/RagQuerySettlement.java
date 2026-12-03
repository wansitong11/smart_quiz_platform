package interview.guide.modules.knowledgebase.service;

import interview.guide.modules.knowledgebase.model.RagQueryTraceEntity;

final class RagQuerySettlement {
  private final RagQueryTraceService traceService;

  RagQuerySettlement(RagQueryTraceService traceService) {
    this.traceService = traceService;
  }

  void settle(RagQueryTraceCollector collector, boolean rejected) {
    settle(collector, rejected, null);
  }

  void settle(RagQueryTraceCollector collector, boolean rejected, String forcedOutcome) {
    if (!collector.toolCalls().isEmpty() && !collector.toolError()) {
      collector.markIntent(RagQueryTraceEntity.INTENT_TOOL);
    }
    if (forcedOutcome != null) {
      collector.markOutcome(forcedOutcome);
    } else if (!rejected) {
      collector.markOutcome(RagQueryTraceEntity.OUTCOME_ANSWERED);
    } else if (collector.toolError()) {
      collector.markOutcome(RagQueryTraceEntity.OUTCOME_TOOL_ERROR);
    } else {
      collector.markOutcome(RagQueryTraceEntity.OUTCOME_NO_HIT);
    }
    traceService.recordAsync(collector);
  }
}
