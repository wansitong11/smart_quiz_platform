package interview.guide.modules.resume.model;

/**
 * 切题结果可用性结论（试卷详情对外契约）。
 * <ul>
 *   <li>{@link #AVAILABLE}：当前切题任务与版本下存在完整可作答的会话与摘要；</li>
 *   <li>{@link #LEGACY_UNVERIFIED}：历史已完成试卷（无切题任务身份），只读核对全部通过，
 *       可复用原有会话作答并查看摘要；不回填任务身份、不自动重切；</li>
 *   <li>{@link #MANUAL_REVIEW_REQUIRED}：核对不通过，需要人工核对，系统不会自动重跑。</li>
 * </ul>
 */
public enum AnalysisAvailability {
  AVAILABLE,
  LEGACY_UNVERIFIED,
  MANUAL_REVIEW_REQUIRED
}
