import type { ResumeDetail } from '../../api/history';

/** 试卷就绪区的展示状态。 */
export type PaperReviewState =
  /** 当前任务或历史核对通过：展示摘要并允许开始作答 */
  | 'usable'
  /** 需要人工核对：不展示零题统计，提示人工核对 */
  | 'manual-review'
  /** 其他（切题未完成等）：维持原有展示 */
  | 'unknown';

export const LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE =
  '该历史试卷的切题记录需要人工核对，系统不会自动重跑';

type AvailabilitySource = Pick<
  ResumeDetail,
  'analysisAvailability' | 'manualReviewReason' | 'currentAnalysisSessionId' | 'canStartPractice'
>;

/**
 * 就绪区展示判定：
 * - 有可作答会话（当前任务或历史核对通过的 legacy 卷）→ usable；
 * - 后端明确要求人工核对 → manual-review（带大白话原因，不给零题统计）；
 * - 其余 → unknown。
 */
export function resolvePaperReviewState(detail: AvailabilitySource | null): PaperReviewState {
  if (!detail) return 'unknown';
  if (detail.analysisAvailability === 'MANUAL_REVIEW_REQUIRED') return 'manual-review';
  if (detail.currentAnalysisSessionId && detail.canStartPractice) return 'usable';
  return 'unknown';
}

/** 人工核对提示文案：优先用后端原因，缺失时回退到固定文案。 */
export function manualReviewMessage(detail: AvailabilitySource | null): string {
  const reason = detail?.manualReviewReason;
  return reason && reason.trim() ? reason : LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE;
}
