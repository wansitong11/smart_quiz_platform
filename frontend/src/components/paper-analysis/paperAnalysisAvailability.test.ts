import assert from 'node:assert/strict';
import test from 'node:test';

import type { AnalysisItem, InterviewItem, ResumeDetail } from '../../api/history';
import {
  buildPaperAvailabilityView,
  canReanalyzePaper,
  CURRENT_PAPER_MANUAL_REVIEW_FALLBACK_MESSAGE,
  LEGACY_COMPLETED_NOTICE,
  LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE,
  manualReviewMessage,
  resolvePaperReviewState,
  resolveReadyStageError,
  selectVerifiedAnalysis,
} from './paperAnalysisAvailability.ts';

const verifiedAnalysis: AnalysisItem = {
  id: 1,
  questionCount: 10,
  totalScore: 100,
  summary: '已核对摘要',
  analyzedAt: '2026-12-04T12:00:00',
  practiceSessionId: 'verified-session',
  topics: ['阅读|10 题|100 分'],
  warnings: [],
};

const unverifiedOtherAnalysis: AnalysisItem = {
  id: 2,
  questionCount: 5,
  totalScore: 50,
  summary: '未核对历史摘要',
  analyzedAt: '2026-12-04T12:05:00',
  practiceSessionId: 'stale-session',
  topics: [],
  warnings: [],
};

const interviewOf = (sessionId: string, status: string): InterviewItem => ({
  id: 1,
  sessionId,
  totalQuestions: 10,
  status,
  overallScore: status === 'EVALUATED' ? 88 : null,
  sourceType: 'PAPER',
  resumeId: 7,
  overallFeedback: null,
  createdAt: '2026-12-04T12:00:00',
  completedAt: status === 'CREATED' || status === 'IN_PROGRESS' ? null : '2026-12-04T12:30:00',
});

const base: Pick<
  ResumeDetail,
  | 'currentAnalysisSessionId'
  | 'canStartPractice'
  | 'analysisAvailability'
  | 'manualReviewReason'
  | 'analysisStatus'
  | 'analysisError'
  | 'analyses'
  | 'interviews'
> = {
  currentAnalysisSessionId: null,
  canStartPractice: false,
  analysisAvailability: null,
  manualReviewReason: null,
  analysisStatus: 'COMPLETED',
  analysisError: undefined,
  analyses: [],
  interviews: [],
};

test('当前任务可作答时进入 usable，保留重新切题并只选当前已核对摘要', () => {
  const detail = {
    ...base,
    currentAnalysisSessionId: 'verified-session',
    canStartPractice: true,
    analysisAvailability: 'AVAILABLE' as const,
    analyses: [unverifiedOtherAnalysis, verifiedAnalysis],
    interviews: [interviewOf('verified-session', 'CREATED')],
  };

  const view = buildPaperAvailabilityView(detail);
  assert.equal(view.reviewState, 'usable');
  assert.equal(view.canStartPractice, true);
  assert.equal(view.canReanalyze, true);
  assert.equal(view.isLegacyCompleted, false);
  assert.equal(view.verifiedAnalysis?.practiceSessionId, 'verified-session');
  assert.equal(resolveReadyStageError(detail), '');
});

test('历史未答或进行中 legacy 试卷保持 usable、允许作答且隐藏重新切题', () => {
  const detail = {
    ...base,
    currentAnalysisSessionId: 'verified-session',
    canStartPractice: true,
    analysisAvailability: 'LEGACY_UNVERIFIED' as const,
    analyses: [verifiedAnalysis],
    interviews: [interviewOf('verified-session', 'IN_PROGRESS')],
  };

  const view = buildPaperAvailabilityView(detail);
  assert.equal(view.reviewState, 'usable');
  assert.equal(view.canStartPractice, true);
  assert.equal(view.canReanalyze, false);
  assert.equal(view.isLegacyCompleted, false);
  assert.equal(view.startActionLabel, '开始作答');
  assert.equal(view.verifiedAnalysis?.practiceSessionId, 'verified-session');
  assert.equal(resolveReadyStageError(detail), '');
});

test('已交卷 COMPLETED/EVALUATED 历史 legacy 试卷不可再练、保留摘要且不触发顶栏错误', () => {
  for (const status of ['COMPLETED', 'EVALUATED']) {
    const detail = {
      ...base,
      currentAnalysisSessionId: 'verified-session',
      canStartPractice: false,
      analysisAvailability: 'LEGACY_UNVERIFIED' as const,
      analyses: [verifiedAnalysis],
      interviews: [interviewOf('verified-session', status)],
    };

    const view = buildPaperAvailabilityView(detail);
    assert.equal(view.reviewState, 'usable');
    assert.equal(view.canStartPractice, false);
    assert.equal(view.canReanalyze, false);
    assert.equal(view.isLegacyCompleted, true);
    assert.equal(view.legacyCompletedNotice, LEGACY_COMPLETED_NOTICE);
    assert.equal(view.verifiedAnalysis?.practiceSessionId, 'verified-session');
    assert.equal(resolveReadyStageError(detail), '');
  }
});

test('legacy 人工核对无草稿时返回 manual-review，不显示零题也不回退 analyses[0]', () => {
  const detail = {
    ...base,
    currentAnalysisSessionId: null,
    canStartPractice: false,
    analysisAvailability: 'MANUAL_REVIEW_REQUIRED' as const,
    manualReviewReason: LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE,
    analyses: [unverifiedOtherAnalysis],
  };

  const view = buildPaperAvailabilityView(detail);
  assert.equal(view.reviewState, 'manual-review');
  assert.equal(view.canStartPractice, false);
  assert.equal(view.canReanalyze, false);
  assert.equal(view.verifiedAnalysis, null);
  assert.equal(view.manualReviewNotice, LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE);
  assert.equal(selectVerifiedAnalysis(detail), null);
  assert.equal(resolveReadyStageError(detail), '');
});

test('legacy 人工核对但存在同版本已答草稿时（后端 currentAnalysisSessionId 恒为 null）仍允许继续作答', () => {
  const detail = {
    ...base,
    currentAnalysisSessionId: null,
    canStartPractice: true,
    analysisAvailability: 'MANUAL_REVIEW_REQUIRED' as const,
    manualReviewReason: LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE,
    analyses: [unverifiedOtherAnalysis],
    interviews: [interviewOf('resumable-session', 'IN_PROGRESS')],
  };

  const view = buildPaperAvailabilityView(detail);
  assert.equal(view.reviewState, 'manual-review-resumable');
  assert.equal(view.canStartPractice, true);
  assert.equal(view.canReanalyze, false);
  assert.equal(view.startActionLabel, '继续作答');
  assert.equal(view.verifiedAnalysis, null);
  assert.equal(view.manualReviewNotice, LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE);
  assert.match(view.resumableDraftNotice ?? '', /继续作答/);
  assert.equal(resolveReadyStageError(detail), '');
});

test('当前试卷人工核对（无 reason）不冒充历史试卷、保留重切，并在有已答草稿时允许继续作答', () => {
  const withoutDraft = {
    ...base,
    currentAnalysisSessionId: null,
    canStartPractice: false,
    analysisAvailability: 'MANUAL_REVIEW_REQUIRED' as const,
    manualReviewReason: null,
    analyses: [unverifiedOtherAnalysis],
  };
  assert.equal(resolvePaperReviewState(withoutDraft), 'manual-review');
  assert.equal(manualReviewMessage(withoutDraft), CURRENT_PAPER_MANUAL_REVIEW_FALLBACK_MESSAGE);
  assert.equal(canReanalyzePaper(withoutDraft), true);
  assert.equal(selectVerifiedAnalysis(withoutDraft), null);

  const withDraft = {
    ...withoutDraft,
    canStartPractice: true,
  };
  const view = buildPaperAvailabilityView(withDraft);
  assert.equal(view.reviewState, 'manual-review-resumable');
  assert.equal(view.canStartPractice, true);
  assert.equal(view.canReanalyze, true);
  assert.equal(view.startActionLabel, '继续作答');
  assert.equal(view.manualReviewNotice, CURRENT_PAPER_MANUAL_REVIEW_FALLBACK_MESSAGE);
  assert.equal(view.verifiedAnalysis, null);
  assert.equal(resolveReadyStageError(withDraft), '');
});

test('切题未完成与失败状态：未完成返回 unknown，FAILED 透出分析失败原因', () => {
  const pending = { ...base, analysisStatus: 'PROCESSING' as const };
  assert.equal(resolvePaperReviewState(pending), 'unknown');
  assert.equal(resolvePaperReviewState(null), 'unknown');
  assert.equal(manualReviewMessage(null), LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE);

  const failed = {
    ...base,
    analysisStatus: 'FAILED' as const,
    analysisError: '模型响应格式错误',
  };
  assert.equal(resolveReadyStageError(failed), '模型响应格式错误');
  assert.equal(resolveReadyStageError({ ...failed, canStartPractice: true }), '');
});
