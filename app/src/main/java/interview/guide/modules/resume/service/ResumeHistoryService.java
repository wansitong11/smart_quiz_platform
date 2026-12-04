package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.infrastructure.export.PdfExportService;
import interview.guide.modules.resume.mapper.ResumeMapper;
import interview.guide.modules.practice.model.InterviewHistoryItemDTO;
import interview.guide.modules.practice.service.InterviewPersistenceService;
import interview.guide.modules.resume.model.PaperAnalysisEntity;
import interview.guide.modules.resume.model.AnalysisAvailability;
import interview.guide.modules.resume.model.ResumeDetailDTO;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.resume.model.ResumeListItemDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;

/**
 * 简历历史服务
 * 简历历史和导出简历分析报告
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ResumeHistoryService {

    private final ResumePersistenceService resumePersistenceService;
    private final InterviewPersistenceService interviewPersistenceService;
    private final PdfExportService pdfExportService;
    private final ObjectMapper objectMapper;
    private final ResumeMapper resumeMapper;
    private final OwnerScope ownerScope;
    private final PaperExtractionAvailability extractionAvailability;

    /**
     * 获取所有简历列表
     */
    public List<ResumeListItemDTO> getAllResumes() {
        List<PracticePaperEntity> resumes = resumePersistenceService.findAllResumes();

        return resumes.stream().map(resume -> {
            // 获取最新分析结果的分数
            Integer latestScore = null;
            LocalDateTime lastAnalyzedAt = null;
            Optional<PaperAnalysisEntity> analysisOpt = resumePersistenceService.getLatestAnalysis(resume.getId());
            if (analysisOpt.isPresent()) {
                PaperAnalysisEntity analysis = analysisOpt.get();
                latestScore = analysis.getTotalScore();
                lastAnalyzedAt = analysis.getAnalyzedAt();
            }

            // 获取面试次数
            int interviewCount = interviewPersistenceService.findByResumeId(resume.getId()).size();

            // 使用 MapStruct 映射
            return new ResumeListItemDTO(
                resume.getId(),
                resume.getOriginalFilename(),
                resume.getFileSize(),
                resume.getUploadedAt(),
                resume.getAccessCount(),
                latestScore,
                lastAnalyzedAt,
                interviewCount,
                resume.getAnalysisStatus(),
                resume.getAnalysisError(),
                resume.getRecognitionStatus()
            );
        }).toList();
    }

    /**
     * 获取简历详情（包含分析历史）
     */
    public ResumeDetailDTO getResumeDetail(Long id) {
        Optional<PracticePaperEntity> resumeOpt = resumePersistenceService.findById(id);
        if (resumeOpt.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }

        PracticePaperEntity resume = resumeOpt.get();

        // 获取所有解析摘要记录（JSON 字段在持久化服务里解析）
        List<PaperAnalysisEntity> analyses = resumePersistenceService.findAnalysesByResumeId(id);
        List<ResumeDetailDTO.AnalysisHistoryDTO> analysisHistory = analyses.stream()
            .map(resumePersistenceService::toAnalysisHistoryDTO)
            .toList();

        List<PracticeSessionEntity> sessions = interviewPersistenceService.findByResumeId(id);
        List<InterviewHistoryItemDTO> interviewHistory = resumeMapper.toInterviewHistoryList(sessions);
        // 可用性核对：当前任务命中 → AVAILABLE；历史已完成试卷（analysis_task_id 为空）核对通过 →
        // LEGACY_UNVERIFIED（复用原会话作答并看摘要，不回填任务身份、不自动重切）；其余 →
        // MANUAL_REVIEW_REQUIRED（人工核对提示）。
        PaperExtractionAvailability.ReviewOutcome availability =
            extractionAvailability.review(resume, sessions, analyses);
        String currentSessionId = availability.session() == null
            ? null : availability.session().getSessionId();
        Long viewerId = ownerScope.currentUserId();
        Set<String> answered = interviewPersistenceService.findPaperSessionIdsWithAnswers(id);
        boolean ownsPaper = viewerId != null && Objects.equals(viewerId, resume.getOwnerId());
        boolean outdatedActive = sessions.stream().anyMatch(session -> "PAPER".equals(session.getSourceType())
            && Objects.equals(session.getOwnerId(), viewerId)
            && (session.getStatus() == PracticeSessionEntity.SessionStatus.IN_PROGRESS
                || (session.getStatus() == PracticeSessionEntity.SessionStatus.CREATED
                    && answered.contains(session.getSessionId())))
            && !Objects.equals(session.getPaperContentRevision(), resume.getContentRevision()));
        boolean resumable = sessions.stream().anyMatch(session -> "PAPER".equals(session.getSourceType())
            && Objects.equals(session.getOwnerId(), viewerId)
            && answered.contains(session.getSessionId())
            && (session.getStatus() == PracticeSessionEntity.SessionStatus.CREATED
                || session.getStatus() == PracticeSessionEntity.SessionStatus.IN_PROGRESS)
            && Objects.equals(session.getPaperContentRevision(), resume.getContentRevision()));
        boolean legacyCompleted = availability.availability() == AnalysisAvailability.LEGACY_UNVERIFIED
            && availability.session() != null
            && (availability.session().getStatus() == PracticeSessionEntity.SessionStatus.COMPLETED
                || availability.session().getStatus() == PracticeSessionEntity.SessionStatus.EVALUATED);
        boolean canCreate = currentSessionId != null
            && !legacyCompleted
            && resume.getInputStatus() == AsyncTaskStatus.COMPLETED
            && (resume.getRecognitionStatus() == RecognitionStatus.NONE
                || resume.getRecognitionStatus() == RecognitionStatus.READY);
        boolean canStart = ownsPaper && !outdatedActive && (resumable || canCreate);
        // 可用性结论只在试卷已切完时给出；未完成（还在切题/失败）保持 null，不提前下人工核对结论。
        AnalysisAvailability analysisAvailability = resume.getAnalysisStatus() == AsyncTaskStatus.COMPLETED
            ? availability.availability() : null;
        // 人工核对原因只对历史已完成试卷透出固定提示；当前任务结果不完整沿用前端原文案，不在 DTO 里造新原因。
        String manualReviewReason = analysisAvailability == AnalysisAvailability.MANUAL_REVIEW_REQUIRED
            && resume.getAnalysisTaskId() == null
            ? PaperExtractionAvailability.LEGACY_MANUAL_REVIEW_MESSAGE
            : null;

        return new ResumeDetailDTO(
            resume.getId(),
            resume.getOriginalFilename(),
            resume.getFileSize(),
            resume.getContentType(),
            resume.getStorageUrl(),
            resume.getUploadedAt(),
            resume.getAccessCount(),
            resume.getResumeText(),
            resume.getAnalysisStatus(),
            resume.getAnalysisError(),
            resume.getRecognitionStatus(),
            resume.getRecognitionError(),
            resume.getInputStatus(),
            resume.getInputError(),
            resume.getPageCount(),
            currentSessionId,
            canStart,
            analysisAvailability,
            manualReviewReason,
            analysisHistory,
            interviewHistory
        );
    }

    /**
     * 导出试卷解析报告为 PDF
     */
    public ExportResult exportAnalysisPdf(Long resumeId) {
        Optional<PracticePaperEntity> resumeOpt = resumePersistenceService.findById(resumeId);
        if (resumeOpt.isEmpty()) {
            // 越权 / 不存在统一 404（决策 5）
            throw new BusinessException(ErrorCode.NOT_FOUND, "试卷不存在或无权访问");
        }

        PracticePaperEntity resume = resumeOpt.get();
        Optional<PaperAnalysisEntity> analysisOpt = resumePersistenceService.getLatestAnalysis(resumeId);
        if (analysisOpt.isEmpty()) {
            throw new BusinessException(ErrorCode.PAPER_EXTRACTION_NOT_FOUND);
        }

        try {
            byte[] pdfBytes = pdfExportService.exportPaperAnalysis(
                resume, resumePersistenceService.toAnalysisHistoryDTO(analysisOpt.get()));
            String filename = "试卷解析报告_" + resume.getOriginalFilename() + ".pdf";

            return new ExportResult(pdfBytes, filename);
        } catch (Exception e) {
            log.error("导出PDF失败: resumeId={}", resumeId, e);
            throw new BusinessException(ErrorCode.EXPORT_PDF_FAILED, "导出PDF失败: " + e.getMessage());
        }
    }

    /**
     * PDF导出结果
     */
    public record ExportResult(byte[] pdfBytes, String filename) {}
}

