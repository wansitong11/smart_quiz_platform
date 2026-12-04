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

/** 当前试卷（有切题任务身份）核对不通过时的兜底提示，不冒充历史试卷。 */
export const CURRENT_PAPER_MANUAL_REVIEW_FALLBACK_MESSAGE =
  '当前切题结果不完整，请人工核对后重试';

type AvailabilitySource = Pick<
  ResumeDetail,
  'analysisAvailability' | 'manualReviewReason' | 'currentAnalysisSessionId' | 'canStartPractice'
>;

/**
 * 就绪区展示判定：
 * - 有可续答会话（已答未交卷、同版本）→ usable，即便切题结论是人工核对也不遮挡续答；
 * - 有可作答会话（当前任务或历史核对通过的 legacy 卷）→ usable；
 * - 后端明确要求人工核对且无可续答会话 → manual-review（带大白话原因，不给零题统计）；
 * - 其余 → unknown。
 */
export function resolvePaperReviewState(detail: AvailabilitySource | null): PaperReviewState {
  if (!detail) return 'unknown';
  // 可续答优先：有同版本已答未交卷会话时，用户应能继续作答，不被人工核对提示遮挡。
  if (detail.canStartPractice && detail.currentAnalysisSessionId) return 'usable';
  if (detail.analysisAvailability === 'MANUAL_REVIEW_REQUIRED') return 'manual-review';
  return 'unknown';
}

/**
 * 人工核对提示文案：优先用后端原因。
 * 后端只对历史已完成试卷（无切题任务身份）透出固定原因；当前试卷核对不通过时 reason 为 null，
 * 此时不能回退到"历史试卷"文案，否则会把新试卷误称为历史试卷。
 */
export function manualReviewMessage(detail: AvailabilitySource | null): string {
  // detail 缺失（拿不到详情）时按历史试卷兜底，与后端"拿不到就人工核对"一致。
  if (!detail) return LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE;
  const reason = detail?.manualReviewReason;
  if (reason && reason.trim()) return reason;
  // 历史试卷核对不通过时后端必带固定原因；走到这里 reason 为空说明是当前试卷核对不通过。
  return CURRENT_PAPER_MANUAL_REVIEW_FALLBACK_MESSAGE;
}
