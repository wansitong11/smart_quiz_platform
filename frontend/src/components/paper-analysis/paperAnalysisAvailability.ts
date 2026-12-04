import type { AnalysisItem, ResumeDetail } from '../../api/history';

/** 试卷就绪区的展示状态。 */
export type PaperReviewState =
  /** 当前任务或历史核对通过：展示摘要并允许查看或开始作答 */
  | 'usable'
  /** 需要人工核对，但存在同版本已答未交卷草稿：展示核对提示并允许继续作答 */
  | 'manual-review-resumable'
  /** 需要人工核对且无可续答草稿：不展示零题统计，仅提示人工核对 */
  | 'manual-review'
  /** 其他（切题未完成 / 失败等）：维持原有展示 */
  | 'unknown';

export const LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE =
  '该历史试卷的切题记录需要人工核对，系统不会自动重跑';

/** 当前试卷（有切题任务身份）核对不通过时的兜底提示，不冒充历史试卷。 */
export const CURRENT_PAPER_MANUAL_REVIEW_FALLBACK_MESSAGE =
  '当前切题结果不完整，请人工核对后重试';

export const LEGACY_COMPLETED_NOTICE =
  '该历史试卷已完成作答，历史试卷不支持再练，可在「答题记录」中查看历史报告';

export type AvailabilitySource = Pick<
  ResumeDetail,
  'analysisAvailability' | 'manualReviewReason' | 'currentAnalysisSessionId' | 'canStartPractice'
> &
  Partial<Pick<ResumeDetail, 'analysisStatus' | 'analysisError' | 'analyses' | 'interviews'>>;

export interface PaperAvailabilityView {
  reviewState: PaperReviewState;
  verifiedAnalysis: AnalysisItem | null;
  canStartPractice: boolean;
  canReanalyze: boolean;
  isLegacyCompleted: boolean;
  isLegacyManualReview: boolean;
  startActionLabel: '继续作答' | '开始作答';
  manualReviewNotice: string;
  resumableDraftNotice: string | null;
  legacyCompletedNotice: string | null;
}

export function isLegacyManualReview(detail: AvailabilitySource | null): boolean {
  return Boolean(detail?.manualReviewReason && detail.manualReviewReason.trim());
}

export function isLegacyCompletedPaper(detail: AvailabilitySource | null): boolean {
  if (
    detail?.analysisAvailability !== 'LEGACY_UNVERIFIED' ||
    detail.canStartPractice === true ||
    !detail.currentAnalysisSessionId
  ) {
    return false;
  }
  const matched = detail.interviews?.find(
    item => item.sessionId === detail.currentAnalysisSessionId,
  );
  return matched?.status === 'COMPLETED' || matched?.status === 'EVALUATED';
}

export function canReanalyzePaper(detail: AvailabilitySource | null): boolean {
  if (detail?.analysisAvailability === 'LEGACY_UNVERIFIED' || isLegacyManualReview(detail)) {
    return false;
  }
  return true;
}

export function selectVerifiedAnalysis(detail: AvailabilitySource | null): AnalysisItem | null {
  if (
    !detail?.currentAnalysisSessionId ||
    detail.analysisAvailability === 'MANUAL_REVIEW_REQUIRED'
  ) {
    return null;
  }
  return (
    detail.analyses?.find(
      analysis => analysis.practiceSessionId === detail.currentAnalysisSessionId,
    ) ?? null
  );
}

export function resolveReadyStageError(detail: AvailabilitySource | null): string {
  if (!detail) return '';
  if (
    detail.canStartPractice === true ||
    detail.analysisAvailability === 'MANUAL_REVIEW_REQUIRED' ||
    detail.analysisAvailability === 'LEGACY_UNVERIFIED' ||
    detail.analysisAvailability === 'AVAILABLE'
  ) {
    return '';
  }
  return detail.analysisError || '当前切题结果不可用，请先核对';
}

/**
 * 就绪区展示判定（严格对齐后端契约：MANUAL_REVIEW_REQUIRED 下 currentAnalysisSessionId 恒为 null）：
 * - MANUAL_REVIEW_REQUIRED 且 canStartPractice 为 true → manual-review-resumable；
 * - MANUAL_REVIEW_REQUIRED 且 canStartPractice 为 false → manual-review；
 * - AVAILABLE / LEGACY_UNVERIFIED 且存在已核对的 currentAnalysisSessionId → usable；
 * - 其余 → unknown。
 */
export function resolvePaperReviewState(detail: AvailabilitySource | null): PaperReviewState {
  if (!detail) return 'unknown';
  if (detail.analysisAvailability === 'MANUAL_REVIEW_REQUIRED') {
    return detail.canStartPractice === true ? 'manual-review-resumable' : 'manual-review';
  }
  if (
    (detail.analysisAvailability === 'AVAILABLE' ||
      detail.analysisAvailability === 'LEGACY_UNVERIFIED') &&
    Boolean(detail.currentAnalysisSessionId)
  ) {
    return 'usable';
  }
  return 'unknown';
}

/**
 * 人工核对提示文案：优先用后端原因。
 * 后端只对历史已完成试卷（无切题任务身份）透出固定原因；当前试卷核对不通过时 reason 为 null，
 * 此时不能回退到"历史试卷"文案，否则会把新试卷误称为历史试卷。
 */
export function manualReviewMessage(detail: AvailabilitySource | null): string {
  if (!detail) return LEGACY_MANUAL_REVIEW_FALLBACK_MESSAGE;
  const reason = detail.manualReviewReason;
  if (reason && reason.trim()) return reason;
  return CURRENT_PAPER_MANUAL_REVIEW_FALLBACK_MESSAGE;
}

export function buildPaperAvailabilityView(detail: AvailabilitySource | null): PaperAvailabilityView {
  const reviewState = resolvePaperReviewState(detail);
  const legacyManualReview = isLegacyManualReview(detail);
  const legacyCompleted = isLegacyCompletedPaper(detail);
  const resumableDraftNotice =
    reviewState === 'manual-review-resumable'
      ? legacyManualReview
        ? '当前存在同版本未交卷的作答草稿，可先继续作答；系统不会新建会话或自动重切'
        : '当前存在同版本未交卷的作答草稿，可先继续作答'
      : null;

  return {
    reviewState,
    verifiedAnalysis: selectVerifiedAnalysis(detail),
    canStartPractice: detail?.canStartPractice === true,
    canReanalyze: canReanalyzePaper(detail),
    isLegacyCompleted: legacyCompleted,
    isLegacyManualReview: legacyManualReview,
    startActionLabel: reviewState === 'manual-review-resumable' ? '继续作答' : '开始作答',
    manualReviewNotice: manualReviewMessage(detail),
    resumableDraftNotice,
    legacyCompletedNotice: legacyCompleted ? LEGACY_COMPLETED_NOTICE : null,
  };
}
