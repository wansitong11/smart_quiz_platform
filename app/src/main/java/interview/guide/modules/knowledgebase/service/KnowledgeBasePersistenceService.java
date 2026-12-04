package interview.guide.modules.knowledgebase.service;

import interview.guide.modules.auth.security.OwnerScope;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.repository.VectorRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;
import java.util.Objects;

/**
 * 知识库持久化服务
 * 处理所有需要事务的数据库操作
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeBasePersistenceService {

    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final VectorRepository vectorRepository;
    private final KbCategoryService categoryService;
    private final OwnerScope ownerScope;
    private final KnowledgeBaseAccessService accessService;

    /**
     * 处理重复知识库（更新访问计数）
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> handleDuplicateKnowledgeBase(KnowledgeBaseEntity kb, String fileHash) {
        log.info("检测到重复知识库，返回已有记录: kbId={}", kb.getId());
        
        // 更新访问计数（在事务中）
        kb.incrementAccessCount();
        knowledgeBaseRepository.save(kb);
        
        // 重复知识库的向量数据应该已经存在，不需要重新向量化；响应契约与新上传保持一致
        return Map.of(
            "knowledgeBase", Map.of(
                "id", kb.getId(),
                "name", kb.getName(),
                "categoryCode", kb.getCategoryCode() != null ? kb.getCategoryCode() : "",
                "category", categoryService.nameOf(kb.getCategoryCode()) != null
                    ? categoryService.nameOf(kb.getCategoryCode()) : "",
                "fileSize", kb.getFileSize(),
                "vectorStatus", kb.getVectorStatus() != null ? kb.getVectorStatus().name() : "PENDING"
            ),
            "storage", Map.of(
                "fileKey", kb.getStorageKey() != null ? kb.getStorageKey() : "",
                "fileUrl", kb.getStorageUrl() != null ? kb.getStorageUrl() : ""
            ),
            "enqueueAccepted", true,
            "message", "检测到重复文件，已返回现有知识库",
            "duplicate", true
        );
    }

    /**
     * 向量化成功后的快照更新（独立短事务调用方保证）：Chunk 数、策略 JSON、完成时间。
     */
    @Transactional(rollbackFor = Exception.class)
    public void updateVectorizationSnapshot(Long knowledgeBaseId, int chunkCount, String vectorConfig) {
        knowledgeBaseRepository.findById(knowledgeBaseId).ifPresent(kb -> {
            kb.setChunkCount(chunkCount);
            kb.setVectorConfig(vectorConfig);
            kb.setVectorizedAt(java.time.LocalDateTime.now());
            kb.setVectorUpdatedAt(java.time.LocalDateTime.now());
            knowledgeBaseRepository.save(kb);
        });
    }

    /**
     * 在锁定知识库行后校验执行代次，登记本次任务，并在同一事务内清理同库遗留临时向量。
     * 仅执行行锁、代次登记与孤儿临时向量清理，Embedding 仍在事务外执行。
     * <p>
     * 清理必须与行锁 + 代次校验绑定：若清理放在登记之后的独立事务里，滞后的旧 worker
     * （执行权已被重新向量化或超时恢复收回）恢复执行时会把新 worker 正在写入的临时向量
     * 当成孤儿删掉。锁内先验权再清理，旧 worker 在这里就会因代次不符抛错，不会碰到向量表。
     */
    @Transactional(rollbackFor = Exception.class)
    public void registerVectorJob(Long knowledgeBaseId, String attemptId, String jobId) {
        KnowledgeBaseEntity kb = knowledgeBaseRepository.findByIdForUpdate(knowledgeBaseId)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (kb.getVectorStatus() != VectorStatus.PROCESSING
            || !Objects.equals(kb.getVectorAttemptId(), attemptId)) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_BASE_VECTORIZATION_FAILED,
                "向量化任务执行权已失效");
        }
        kb.setVectorJobId(jobId);
        knowledgeBaseRepository.save(kb);
        vectorRepository.deleteOrphanTempVectors(knowledgeBaseId, jobId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void activateVectorJobAndUpdateSnapshot(Long knowledgeBaseId, String attemptId,
                                                    String jobId, int chunkCount,
                                                    String vectorConfig) {
        KnowledgeBaseEntity kb = knowledgeBaseRepository.findByIdForUpdate(knowledgeBaseId)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (kb.getVectorStatus() != VectorStatus.PROCESSING
            || !Objects.equals(kb.getVectorAttemptId(), attemptId)
            || !Objects.equals(kb.getVectorJobId(), jobId)) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_BASE_VECTORIZATION_FAILED,
                "向量化任务执行权已失效");
        }
        vectorRepository.deleteByKnowledgeBaseId(knowledgeBaseId);
        // 晋升前先清掉同一知识库下其他任务遗留的临时向量（被强杀的旧任务无法自行清理），
        // 只保留本次任务的临时向量，避免孤儿临时行长期滞留在 vector_store。
        vectorRepository.deleteOrphanTempVectors(knowledgeBaseId, jobId);
        int promoted = vectorRepository.promoteVectorJob(knowledgeBaseId, jobId);
        if (chunkCount <= 0 || promoted != chunkCount) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_BASE_VECTORIZATION_FAILED,
                "向量化结果不完整");
        }
        kb.setChunkCount(chunkCount);
        kb.setVectorConfig(vectorConfig);
        kb.setVectorizedAt(java.time.LocalDateTime.now());
        kb.setVectorUpdatedAt(java.time.LocalDateTime.now());
        kb.setVectorStatus(VectorStatus.COMPLETED);
        kb.setVectorError(null);
        kb.setVectorAttemptId(null);
        knowledgeBaseRepository.save(kb);
    }

    /**
     * 保存新知识库元数据到数据库
     */
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeBaseEntity saveKnowledgeBase(MultipartFile file, String name, String categoryCode,
                                                  String storageKey, String storageUrl, String fileHash) {
        try {
            KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
            kb.setFileHash(fileHash);
            kb.setOwnerId(ownerScope.currentUserId());
            kb.setVisibility(ownerScope.resolveKnowledgeBaseVisibility());
            kb.setName(name != null && !name.trim().isEmpty() ? name : extractNameFromFilename(file.getOriginalFilename()));
            kb.setCategoryCode(categoryCode != null && !categoryCode.trim().isEmpty() ? categoryCode.trim() : null);
            kb.setOriginalFilename(file.getOriginalFilename());
            kb.setFileSize(file.getSize());
            kb.setContentType(file.getContentType());
            kb.setStorageKey(storageKey);
            kb.setStorageUrl(storageUrl);
            // 进展时间初始化：NULL 会被 stale 扫描的阈值比较排除，导致 PENDING 永远不被恢复
            kb.setVectorUpdatedAt(java.time.LocalDateTime.now());

            KnowledgeBaseEntity saved = knowledgeBaseRepository.save(kb);
            log.info("知识库已保存: id={}, name={}, categoryCode={}, hash={}", saved.getId(), saved.getName(),
                saved.getCategoryCode(), fileHash);
            return saved;
        } catch (Exception e) {
            log.error("保存知识库失败: {}", e.getMessage(), e);
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "保存知识库失败");
        }
    }

    /**
     * 手动重新向量化：把知识库重置为 PENDING。
     * <p>
     * 必须锁行后再判定状态：COMPLETED / FAILED / PENDING 才允许重置。
     * PROCESSING 说明有 worker 正持有执行代次在跑，此时直接改 PENDING 会绕过条件更新
     * 的状态保护，让旧 worker 的临时向量清理和新任务的领取互相踩（恢复调度器的超时重置
     * 走 {@code resetStaleVectorProcessing}，带阈值条件，不受本入口影响）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void updateVectorStatusToPending(Long kbId) {
        // 只由 revectorize（请求线程）调用，沿用同一套"可维护"判定；行锁防并发重置互相覆盖
        accessService.requireManageable(kbId);
        KnowledgeBaseEntity kb = knowledgeBaseRepository.findByIdForUpdate(kbId)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (kb.getVectorStatus() == VectorStatus.PROCESSING) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "知识库正在向量化，请等待完成后再重试");
        }

        kb.setVectorStatus(VectorStatus.PENDING);
        kb.setVectorError(null);
        kb.setVectorAttemptId(null);
        kb.setVectorUpdatedAt(java.time.LocalDateTime.now());
        knowledgeBaseRepository.save(kb);

        log.info("知识库向量化状态已更新为 PENDING: kbId={}", kbId);
    }

    /**
     * 从文件名提取知识库名称（去除扩展名）
     */
    private String extractNameFromFilename(String filename) {
        if (filename == null || filename.isEmpty()) {
            return "未命名知识库";
        }
        int lastDot = filename.lastIndexOf('.');
        if (lastDot > 0) {
            return filename.substring(0, lastDot);
        }
        return filename;
    }
}
