package interview.guide.modules.practice.model;

import interview.guide.common.model.AsyncTaskStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 试卷 / 练习材料实体：保存上传的试卷、练习册、讲义等资料原件与解析后的文本，
 * 以文件哈希去重。解析报告见 {@link PaperAnalysisEntity}。
 */
@Entity
@Table(name = "practice_papers", indexes = {
    @Index(name = "idx_practice_paper_owner_hash", columnList = "ownerId,fileHash", unique = true)
})
@Getter
@Setter
public class PracticePaperEntity {

    /** 归属用户：只有本人（管理员 scope=all 例外）能看到与操作 */
    @Column(name = "owner_id")
    private Long ownerId;
    
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    
    // 文件内容的SHA-256哈希值，用于去重
    @Column(nullable = false, unique = true, length = 64)
    private String fileHash;
    
    // 原始文件名
    @Column(nullable = false)
    private String originalFilename;
    
    // 文件大小（字节）
    private Long fileSize;
    
    // 文件类型
    private String contentType;
    
    // RustFS存储的文件Key
    @Column(length = 500)
    private String storageKey;
    
    // RustFS存储的文件URL
    @Column(length = 1000)
    private String storageUrl;
    
    // 解析后的资料文本
    @Column(columnDefinition = "TEXT")
    private String resumeText;
    
    // 上传时间
    @Column(nullable = false)
    private LocalDateTime uploadedAt;
    
    // 最后访问时间
    private LocalDateTime lastAccessedAt;
    
    // 访问次数
    private Integer accessCount = 0;

    // 分析状态（新上传时为 PENDING，异步分析完成后变为 COMPLETED）
    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private AsyncTaskStatus analysisStatus = AsyncTaskStatus.PENDING;

    /**
     * 最后一次有效进展时间（状态变化与心跳都推进），用于卡住任务恢复判定。
     */
    @jakarta.persistence.Column(name = "analysis_updated_at")
    private java.time.LocalDateTime analysisUpdatedAt;

    /**
     * 恢复调度器自动补投次数（手动重试清零），与 Stream retryCount 独立。
     */
    @jakarta.persistence.Column(name = "analysis_recovery_count", nullable = false)
    private int analysisRecoveryCount = 0;

    /**
     * 当前 PROCESSING 执行代次；条件心跳和终态写入必须同时匹配该值。
     */
    @Column(name = "analysis_attempt_id", length = 36)
    private String analysisAttemptId;

    @Column(name = "analysis_task_id", length = 36)
    private String analysisTaskId;

    // 分析错误信息（失败时记录）
    @Column(length = 500)
    private String analysisError;

    // ========== 图片 / 扫描件识别（与切题状态分开） ==========

    @Enumerated(EnumType.STRING)
    @Column(name = "recognition_status", nullable = false, length = 20)
    private RecognitionStatus recognitionStatus = RecognitionStatus.NONE;

    /** PDF_TEXT / PDF_SCAN / IMAGE / DOCX / DOC */
    @Column(name = "source_type", nullable = false, length = 16)
    private String sourceType = "PDF";

    /** 结构预览缓存（行号块树），确认切题时可直接复用。 */
    @Column(name = "structure_json", columnDefinition = "TEXT")
    private String structureJson;

    @Column(name = "structure_hash", length = 64)
    private String structureHash;

    @Column(name = "recognition_error", length = 500)
    private String recognitionError;

    @Column(name = "page_count")
    private Integer pageCount;

    @Column(name = "recognition_attempt_id", length = 36)
    private String recognitionAttemptId;

    @Column(name = "recognition_task_id", length = 36)
    private String recognitionTaskId;

    @Column(name = "recognition_task_owner_id")
    private Long recognitionTaskOwnerId;

    @Column(name = "recognition_updated_at")
    private java.time.LocalDateTime recognitionUpdatedAt;

    @Column(name = "recognition_recovery_count", nullable = false)
    private int recognitionRecoveryCount = 0;

    // ========== 输入处理异步任务（E 阶段） ==========

    @Enumerated(EnumType.STRING)
    @Column(name = "input_status", nullable = false, length = 20)
    private AsyncTaskStatus inputStatus = AsyncTaskStatus.COMPLETED;

    @Column(name = "input_error", length = 500)
    private String inputError;

    @Column(name = "input_attempt_id", length = 36)
    private String inputAttemptId;

    @Column(name = "input_task_id", length = 36)
    private String inputTaskId;

    @Column(name = "input_upload_status", length = 20)
    private String inputUploadStatus;

    @Column(name = "input_upload_attempt_id", length = 36)
    private String inputUploadAttemptId;

    @Column(name = "input_billing_date")
    private java.time.LocalDate inputBillingDate;

    @Column(name = "input_updated_at")
    private java.time.LocalDateTime inputUpdatedAt;

    @Column(name = "input_recovery_count", nullable = false)
    private int inputRecoveryCount = 0;

    /**
     * 当前题目树和页资源的内容代次。任何会改变题面或资源的成功操作都必须原子推进。
     */
    @Column(name = "content_revision", nullable = false)
    private long contentRevision;
    
    @PrePersist
    protected void onCreate() {
        uploadedAt = LocalDateTime.now();
        lastAccessedAt = LocalDateTime.now();
        accessCount = 1;
    }
    
    // Getters and Setters
    public Long getId() {
        return id;
    }
    
    public void setId(Long id) {
        this.id = id;
    }
    
    public String getFileHash() {
        return fileHash;
    }
    
    public void setFileHash(String fileHash) {
        this.fileHash = fileHash;
    }
    
    public String getOriginalFilename() {
        return originalFilename;
    }
    
    public void setOriginalFilename(String originalFilename) {
        this.originalFilename = originalFilename;
    }
    
    public Long getFileSize() {
        return fileSize;
    }
    
    public void setFileSize(Long fileSize) {
        this.fileSize = fileSize;
    }
    
    public String getContentType() {
        return contentType;
    }
    
    public void setContentType(String contentType) {
        this.contentType = contentType;
    }
    
    public String getStorageKey() {
        return storageKey;
    }
    
    public void setStorageKey(String storageKey) {
        this.storageKey = storageKey;
    }
    
    public String getStorageUrl() {
        return storageUrl;
    }
    
    public void setStorageUrl(String storageUrl) {
        this.storageUrl = storageUrl;
    }
    
    public String getResumeText() {
        return resumeText;
    }
    
    public void setResumeText(String resumeText) {
        this.resumeText = resumeText;
    }
    
    public LocalDateTime getUploadedAt() {
        return uploadedAt;
    }
    
    public void setUploadedAt(LocalDateTime uploadedAt) {
        this.uploadedAt = uploadedAt;
    }
    
    public LocalDateTime getLastAccessedAt() {
        return lastAccessedAt;
    }
    
    public void setLastAccessedAt(LocalDateTime lastAccessedAt) {
        this.lastAccessedAt = lastAccessedAt;
    }
    
    public Integer getAccessCount() {
        return accessCount;
    }
    
    public void setAccessCount(Integer accessCount) {
        this.accessCount = accessCount;
    }
    
    public void incrementAccessCount() {
        this.accessCount++;
        this.lastAccessedAt = LocalDateTime.now();
    }

    public AsyncTaskStatus getAnalysisStatus() {
        return analysisStatus;
    }

    public java.time.LocalDateTime getAnalysisUpdatedAt() {
        return analysisUpdatedAt;
    }

    public void setAnalysisUpdatedAt(java.time.LocalDateTime analysisUpdatedAt) {
        this.analysisUpdatedAt = analysisUpdatedAt;
    }

    public int getAnalysisRecoveryCount() {
        return analysisRecoveryCount;
    }

    public void setAnalysisRecoveryCount(int analysisRecoveryCount) {
        this.analysisRecoveryCount = analysisRecoveryCount;
    }

    public String getAnalysisAttemptId() {
        return analysisAttemptId;
    }

    public void setAnalysisAttemptId(String analysisAttemptId) {
        this.analysisAttemptId = analysisAttemptId;
    }

    public String getAnalysisTaskId() {
        return analysisTaskId;
    }

    public String getInputTaskId() {
        return inputTaskId;
    }

    public void setInputTaskId(String inputTaskId) {
        this.inputTaskId = inputTaskId;
    }

    public java.time.LocalDate getInputBillingDate() {
        return inputBillingDate;
    }

    public void setInputBillingDate(java.time.LocalDate inputBillingDate) {
        this.inputBillingDate = inputBillingDate;
    }

    public void setAnalysisTaskId(String analysisTaskId) {
        this.analysisTaskId = analysisTaskId;
    }

    public void setAnalysisStatus(AsyncTaskStatus analysisStatus) {
        this.analysisStatus = analysisStatus;
    }

    public String getAnalysisError() {
        return analysisError;
    }

    public void setAnalysisError(String analysisError) {
        this.analysisError = analysisError;
    }
}

