import assert from 'node:assert/strict';
import test from 'node:test';

import {
  manualReviewMessage,
  resolvePaperReviewState,
  LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE,
} from './paperAnalysisAvailability.ts';

const base = {
  currentAnalysisSessionId: null,
  canStartPractice: false,
  analysisAvailability: null,
  manualReviewReason: null,
};

test('当前任务可作答时进入可用状态，展示摘要并允许开始作答', () => {
  assert.equal(resolvePaperReviewState({
    ...base,
    currentAnalysisSessionId: 'session-1',
    canStartPractice: true,
    analysisAvailability: 'AVAILABLE',
  }), 'usable');
});

test('历史核对通过的 legacy 试卷同样可用，不显示零题', () => {
  assert.equal(resolvePaperReviewState({
    ...base,
    currentAnalysisSessionId: 'legacy-session',
    canStartPractice: true,
    analysisAvailability: 'LEGACY_UNVERIFIED',
  }), 'usable');
});

test('人工核对时不显示零题，只提供核对提示', () => {
  assert.equal(resolvePaperReviewState({
    ...base,
    analysisAvailability: 'MANUAL_REVIEW_REQUIRED',
    manualReviewReason: '该历史试卷的切题记录需要人工核对，系统不会自动重跑',
  }), 'manual-review');
  assert.equal(manualReviewMessage({
    ...base,
    analysisAvailability: 'MANUAL_REVIEW_REQUIRED',
    manualReviewReason: '该历史试卷的切题记录需要人工核对，系统不会自动重跑',
  }), '该历史试卷的切题记录需要人工核对，系统不会自动重跑');
});

test('人工核对缺少后端原因时回退到固定文案', () => {
  assert.equal(manualReviewMessage({
    ...base,
    analysisAvailability: 'MANUAL_REVIEW_REQUIRED',
    manualReviewReason: null,
  }), LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE);
  assert.equal(manualReviewMessage(null), LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE);
});

test('切题未完成时不提前下人工核对结论', () => {
  assert.equal(resolvePaperReviewState({ ...base }), 'unknown');
  assert.equal(resolvePaperReviewState(null), 'unknown');
});
