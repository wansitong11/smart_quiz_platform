package interview.guide.modules.resume.service;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.common.ai.AiCallContextHolder.AiCallContext;
import interview.guide.common.ai.AiCostControl;
import interview.guide.common.ai.AiCostEstimateInput;
import interview.guide.common.ai.AiFeature;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.infrastructure.redis.RedisService;
import interview.guide.modules.resume.model.AnalysisAvailability;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.InterviewSessionDTO;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.service.InterviewPersistenceService;
import interview.guide.modules.practice.port.PracticeSessionPort;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.RecognitionStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 试卷作答服务：把「已切题的试卷」派生成一次可作答的练习会话。
 * <p>
 * 作答可以反复进行：上一次还没交卷就继续用它；已经交卷则从当前试卷结构
 * 新开一次，历史记录保留。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaperAttemptService {

    /** 试卷来源的练习会话 */
    private static final String SOURCE_TYPE_PAPER = "PAPER";

    private final ResumePersistenceService resumePersistenceService;
    private final InterviewPersistenceService interviewPersistenceService;
    private final PracticeSessionPort interviewSessionService;
    private final PaperStructureService structureService;
    private final ResumeUploadService resumeUploadService;
    private final RedisService redisService;
    private final PaperContentGuard paperContentGuard;
    private final AiCostControl aiCostControl;
    private final OwnerScope ownerScope;
    private final PaperExtractionAvailability extractionAvailability;

    /**
     * 开始（或继续）一次作答。
     *
     * @param paperId 试卷 / 练习材料 ID
     * @return 可直接进入作答页的练习会话
     */
    public InterviewSessionDTO startAttempt(Long paperId) {
        // 同一份试卷的「继续 or 新开」判定要串行，避免连点两次各建一次练习
        return redisService.executeWithLock(
            "paper:attempt:lock:" + paperId, 3, TimeUnit.SECONDS,
            () -> startAttemptSerialized(paperId));
    }

    private InterviewSessionDTO startAttemptSerialized(Long paperId) {
        AttemptPlan plan = paperContentGuard.withPaperLock(
            paperId, () -> inspectAttempt(paperId));
        if (plan.resumableSession() != null) {
            return plan.resumableSession();
        }

        // 结构构建可能调用模型或 S3，不占内容锁；构建后用内容代次做栅栏校验。
        PaperStructureService.BuiltStructure built = structureService.build(paperId);
        assertAnswerKeysUsable(paperId, built);

        return paperContentGuard.withPaperLock(
            paperId,
            () -> createAttemptIfContentUnchanged(paperId, plan.contentRevision(), plan.analysisTaskId(), built)
        );
    }

    private AttemptPlan inspectAttempt(Long paperId) {
        PracticePaperEntity paper = requirePaper(paperId);
        List<PracticeSessionEntity> sessions = paperSessions(paperId);
        Set<String> answered = interviewPersistenceService.findPaperSessionIdsWithAnswers(paperId);
        PracticeSessionEntity resumable = findResumableSession(sessions, paper, answered, true);
        if (resumable != null) {
            interviewSessionService.markPaperAttemptStarted(resumable.getSessionId());
            log.info("继续未完成的作答: paperId={}, sessionId={}, status={}",
                paperId, resumable.getSessionId(), resumable.getStatus());
            return new AttemptPlan(
                interviewSessionService.getSession(resumable.getSessionId()),
                paper.getContentRevision(), paper.getAnalysisTaskId()
            );
        }
        // 未作答会话里先核对可用性：历史已完成试卷（analysis_task_id 为空）只有唯一一条
        // 无任务 PAPER 会话且核对全部通过时，未交卷直接复用该会话开始作答，已交卷则硬拒绝再练，
        // 不进入结构构建、不自动重切、不回填任务身份；核对不通过一律提示人工核对，绝不新建会话。
        PaperExtractionAvailability.ReviewOutcome outcome = requireCurrentExtraction(paper, sessions);
        if (outcome.availability() == AnalysisAvailability.LEGACY_UNVERIFIED
            && outcome.session() != null) {
            return new AttemptPlan(
                resumeLegacySessionOrReject(paperId, outcome.session()),
                paper.getContentRevision(), paper.getAnalysisTaskId());
        }
        // 当前切题任务（analysis_task_id 非空）的无答案草稿仍按原逻辑复用：核对通过后
        // findResumableSession(..., false) 命中同版本 CREATED 草稿，避免误进结构构建新建会话。
        resumable = findResumableSession(sessions, paper, answered, false);
        if (resumable != null) {
            interviewSessionService.markPaperAttemptStarted(resumable.getSessionId());
            return new AttemptPlan(interviewSessionService.getSession(resumable.getSessionId()),
                paper.getContentRevision(), paper.getAnalysisTaskId());
        }
        return new AttemptPlan(null, paper.getContentRevision(), paper.getAnalysisTaskId());
    }

    private void assertAnswerKeysUsable(
        Long paperId,
        PaperStructureService.BuiltStructure built
    ) {
        PaperTree paperTree = built.paperTree();
        if (hasUnusableDeterministicAnswerKeys(paperTree)) {
            PracticePaperEntity paper = requirePaper(paperId);
            if (paper.getAnalysisStatus() == AsyncTaskStatus.PROCESSING) {
                throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "答案键正在重新生成，请稍后再开始作答");
            }
            reanalyzeWithIndependentBudget(paperId);
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                "检测到部分题目缺少候选答案，已自动重新分析，请稍后再开始作答");
        }
    }

    /**
     * 开始作答触发的自动重切是独立异步任务：同步请求结束后会结算自己的预占，
     * 后台消费者必须使用新的操作号，否则重切成本会落在已结算的旧操作上而丢失。
     */
    private void reanalyzeWithIndependentBudget(Long paperId) {
        AiCallContext parent = AiCallContextHolder.get();
        String operationId = UUID.randomUUID().toString();
        AiCallContext asyncContext = new AiCallContext(
            parent == null ? null : parent.userId(),
            AiFeature.PAPER_EXTRACTION,
            "startAttempt.reanalyze",
            UUID.randomUUID().toString(),
            operationId,
            "ASYNC"
        );
        aiCostControl.reserveOrThrow(
            operationId,
            asyncContext.userId(),
            asyncContext.feature(),
            new AiCostEstimateInput(1L, null, null, null, null));
        try {
            AiCallContextHolder.runWith(
                asyncContext, () -> resumeUploadService.reanalyze(paperId));
        } catch (RuntimeException e) {
            aiCostControl.finalize(operationId);
            throw e;
        }
    }

    private InterviewSessionDTO createAttemptIfContentUnchanged(
        Long paperId,
        long expectedRevision,
        String expectedAnalysisTaskId,
        PaperStructureService.BuiltStructure built
    ) {
        PracticePaperEntity paper = requirePaper(paperId);
        if (paper.getContentRevision() != expectedRevision) {
            throw new BusinessException(
                ErrorCode.PAPER_CONTENT_CHANGED,
                "试卷内容在开始作答前已更新，请重新开始一次作答"
            );
        }
        if (!Objects.equals(paper.getAnalysisTaskId(), expectedAnalysisTaskId)) {
            throw new BusinessException(ErrorCode.PAPER_CONTENT_CHANGED, "切题任务已更新，请重新开始作答");
        }
        List<PracticeSessionEntity> sessions = paperSessions(paperId);
        Set<String> answered = interviewPersistenceService.findPaperSessionIdsWithAnswers(paperId);
        PracticeSessionEntity resumable = findResumableSession(sessions, paper, answered, true);
        if (resumable != null) {
            interviewSessionService.markPaperAttemptStarted(resumable.getSessionId());
            return interviewSessionService.getSession(resumable.getSessionId());
        }
        // 结构构建后二次核对：legacy 唯一事实来源是核对结论，核对通过按状态复用或拒绝再练，
        // 禁止进入下面的新建分支（新建第二条无任务会话会把历史试卷永久降级为人工核对）。
        PaperExtractionAvailability.ReviewOutcome outcome = requireCurrentExtraction(paper, sessions);
        if (outcome.availability() == AnalysisAvailability.LEGACY_UNVERIFIED
            && outcome.session() != null) {
            return resumeLegacySessionOrReject(paperId, outcome.session());
        }
        // 新建会话只能从有切题任务身份的历史记录重建；analysis_task_id 为空的历史试卷
        // 到这里必然是核对不通过（已在 requireCurrentExtraction 抛出人工核对提示），硬拒绝新建。
        if (paper.getAnalysisTaskId() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                "该历史试卷需要人工核对，系统不会自动重跑");
        }
        PracticeSessionEntity template = outcome.session();

        // 新一次作答必须从当前试卷结构重建，不能沿用上一场的 PaperTree。
        // 否则内容更新后会出现“旧题目树 + 新内容版本号”，绕过后续版本校验。
        PaperTree paperTree = built.paperTree();
        List<InterviewQuestionDTO> questions = paperTree.flattenQuestions().stream()
            .map(InterviewQuestionDTO::withoutAnswer)
            .toList();
        InterviewSessionDTO session = interviewSessionService.createSessionFromQuestions(
            questions,
            paperTree.withQuestions(questions),
            template.getLlmProvider(),
            template.getSkillId(),
            template.getDifficulty(),
            null,
            template.getSubjectCategory(),
            paperId,
            SOURCE_TYPE_PAPER
        );
        interviewSessionService.markPaperAttemptStarted(session.sessionId());
        log.info("试卷重新作答: paperId={}, 新会话={}, 题数={}", paperId, session.sessionId(), questions.size());
        return interviewSessionService.getSession(session.sessionId());
    }

    /**
     * 从一次已有的试卷练习再开一次作答（报告页「再练一遍」）。
     *
     * @param sessionId 已有的试卷练习会话
     * @return 可直接进入作答页的练习会话
     */
    public InterviewSessionDTO startAttemptFromSession(String sessionId) {
        PracticeSessionEntity session = interviewPersistenceService.findBySessionId(sessionId)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "答题记录不存在或无权访问"));
        Long paperId = session.getResumeId();
        if (paperId == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "这次练习不是来自上传的试卷，无法再练一遍");
        }
        // 历史已完成试卷（analysis_task_id 为空）不支持再练：再练会新建会话，
        // 使该试卷出现两条无任务会话并被永久降级为人工核对。
        PracticePaperEntity paper = requirePaper(paperId);
        if (paper.getAnalysisTaskId() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "历史试卷不支持再练，请先人工核对");
        }
        return startAttempt(paperId);
    }

    private InterviewSessionDTO resumeLegacySessionOrReject(
        Long paperId,
        PracticeSessionEntity legacySession
    ) {
        if (legacySession.getStatus() == PracticeSessionEntity.SessionStatus.COMPLETED
            || legacySession.getStatus() == PracticeSessionEntity.SessionStatus.EVALUATED) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "历史试卷不支持再练，请先人工核对");
        }
        interviewSessionService.markPaperAttemptStarted(legacySession.getSessionId());
        log.info("复用历史试卷原会话作答: paperId={}, sessionId={}",
            paperId, legacySession.getSessionId());
        return interviewSessionService.getSession(legacySession.getSessionId());
    }

    private void assertPaperReadyForAttempt(PracticePaperEntity paper) {
        if (paper.getInputStatus() != AsyncTaskStatus.COMPLETED) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "原始文件尚未处理完成");
        }
        RecognitionStatus recognition = paper.getRecognitionStatus();
        if (recognition != RecognitionStatus.NONE && recognition != RecognitionStatus.READY) {
            throw new BusinessException(
                ErrorCode.BAD_REQUEST,
                "试卷仍在识别或等待校对，请完成识别并确认切题后再开始作答"
            );
        }
        if (paper.getAnalysisStatus() != AsyncTaskStatus.COMPLETED) {
            throw new BusinessException(
                ErrorCode.BAD_REQUEST,
                "试卷正在切题，请稍后再开始作答"
            );
        }
    }

    private PracticePaperEntity requirePaper(Long paperId) {
        PracticePaperEntity paper = resumePersistenceService.findById(paperId)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        Long ownerId = ownerScope.currentUserId();
        if (ownerId == null || !Objects.equals(ownerId, paper.getOwnerId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return paper;
    }

    private PaperExtractionAvailability.ReviewOutcome requireCurrentExtraction(
        PracticePaperEntity paper, List<PracticeSessionEntity> sessions) {
        assertPaperReadyForAttempt(paper);
        boolean legacy = paper.getAnalysisTaskId() == null;
        if (sessions.isEmpty() && !legacy) {
            throw new BusinessException(ErrorCode.PAPER_NO_QUESTION_FOUND, "该材料还没有切题结果，请先完成切题");
        }
        if (legacy && sessions.stream()
            .filter(session -> SOURCE_TYPE_PAPER.equals(session.getSourceType())
                && session.getAnalysisTaskId() == null)
            .anyMatch(session -> !Objects.equals(session.getPaperContentRevision(), paper.getContentRevision()))) {
            // legacy 会话冻结版本与当前卷不一致：不复用、不新建，明确提示版本已变更。
            throw new BusinessException(ErrorCode.PAPER_CONTENT_CHANGED, "该历史试卷版本已变更");
        }
        PaperExtractionAvailability.ReviewOutcome outcome = extractionAvailability.review(
            paper, sessions, resumePersistenceService.findAnalysesByResumeId(paper.getId()));
        if (outcome.session() == null) {
            // 历史已完成试卷核对不通过时提示人工核对且不自动重跑；当前任务结果不完整时沿用原文案。
            String reason = outcome.manualReviewReason() != null
                ? outcome.manualReviewReason() : "当前切题结果不完整，请人工核对";
            throw new BusinessException(ErrorCode.BAD_REQUEST, reason);
        }
        // 会话冻结版本与当前卷不一致时：不复用、不新建，提示版本已变更。
        // 仅历史试卷（legacy）在此兜底：核对与开始之间内容被更新时明确提示版本已变更，
        // 覆盖 legacy 会话冻结旧版本的窗口；当前任务由 review 与后续 expectedRevision 校验负责。
        if (legacy && !Objects.equals(outcome.paperContentRevision(), paper.getContentRevision())) {
            throw new BusinessException(ErrorCode.PAPER_CONTENT_CHANGED, "该历史试卷版本已变更");
        }
        return outcome;
    }

    private List<PracticeSessionEntity> paperSessions(Long paperId) {
        List<PracticeSessionEntity> sessions = interviewPersistenceService.findByResumeId(paperId).stream()
            .filter(session -> SOURCE_TYPE_PAPER.equals(session.getSourceType()))
            .toList();
        return sessions;
    }

    private void assertContentRevision(PracticeSessionEntity session, PracticePaperEntity paper) {
        Long frozenRevision = session.getPaperContentRevision();
        if (!Objects.equals(frozenRevision, paper.getContentRevision())) {
            throw new BusinessException(
                ErrorCode.PAPER_CONTENT_CHANGED,
                "试卷内容已更新，请重新开始一次作答"
            );
        }
    }

    /**
     * 找到可以继续作答的会话。
     * <p>
     * 进行中会话如果版本已过期必须拒绝，避免覆盖用户答案；未开始草稿没有答案，
     * 版本过期时可以直接忽略，让后续流程按当前结构新建会话。这样旧草稿不会永久
     * 阻塞用户开始作答。
     */
    private PracticeSessionEntity findResumableSession(
        List<PracticeSessionEntity> sessions,
        PracticePaperEntity paper,
        Set<String> answered,
        boolean answeredOnly
    ) {
        // 先行校验全部进行中 / 已答会话的版本，与详情页 outdatedActive 保持一致，避免列表顺序影响。
        for (PracticeSessionEntity session : sessions) {
            if (!Objects.equals(session.getOwnerId(), paper.getOwnerId())) {
                continue;
            }
            if ((session.getStatus() == PracticeSessionEntity.SessionStatus.IN_PROGRESS
                    || (session.getStatus() == PracticeSessionEntity.SessionStatus.CREATED
                        && answered.contains(session.getSessionId())))
                && !hasCurrentContentRevision(session, paper)) {
                assertContentRevision(session, paper);
            }
        }
        for (PracticeSessionEntity session : sessions) {
            if (!Objects.equals(session.getOwnerId(), paper.getOwnerId())) {
                continue;
            }
            if (answeredOnly && !answered.contains(session.getSessionId())) {
                continue;
            }
            if (!answered.contains(session.getSessionId())
                && (paper.getAnalysisTaskId() == null
                    || (!Objects.equals(session.getAnalysisTaskId(), paper.getAnalysisTaskId())
                        && !Objects.equals(session.getSourceAnalysisTaskId(), paper.getAnalysisTaskId())))) {
                continue;
            }
            if (answered.contains(session.getSessionId())
                && (session.getStatus() == PracticeSessionEntity.SessionStatus.CREATED
                    || session.getStatus() == PracticeSessionEntity.SessionStatus.IN_PROGRESS)
                && !hasCurrentContentRevision(session, paper)) {
                assertContentRevision(session, paper);
            }
            if (session.getStatus() == PracticeSessionEntity.SessionStatus.IN_PROGRESS) {
                assertContentRevision(session, paper);
                return session;
            }
            if (session.getStatus() == PracticeSessionEntity.SessionStatus.CREATED) {
                if (hasCurrentContentRevision(session, paper)) {
                    return session;
                }
                log.info("忽略内容版本过期的未开始草稿: paperId={}, sessionId={}, "
                        + "sessionRevision={}, paperRevision={}",
                    paper.getId(), session.getSessionId(), session.getPaperContentRevision(),
                    paper.getContentRevision());
            }
        }
        return null;
    }

    private boolean hasCurrentContentRevision(PracticeSessionEntity session,
                                              PracticePaperEntity paper) {
        return Objects.equals(session.getPaperContentRevision(), paper.getContentRevision());
    }

    private boolean hasUnusableDeterministicAnswerKeys(PaperTree tree) {
        return tree.flattenQuestions().stream()
        .filter(InterviewQuestionDTO::isDeterministicGrading)
        .anyMatch(question -> !question.hasUsableAnswerKey());
    }

    private record AttemptPlan(InterviewSessionDTO resumableSession, long contentRevision,
                               String analysisTaskId) {
    }
}
