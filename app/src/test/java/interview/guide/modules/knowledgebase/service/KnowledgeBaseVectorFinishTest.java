package interview.guide.modules.knowledgebase.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.repository.VectorRepository;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class KnowledgeBaseVectorFinishTest {
  private final KnowledgeBaseRepository repository = mock(KnowledgeBaseRepository.class);
  private final VectorRepository vectors = mock(VectorRepository.class);
  private final KnowledgeBasePersistenceService service = new KnowledgeBasePersistenceService(
      repository, vectors, mock(KbCategoryService.class), mock(OwnerScope.class),
      mock(KnowledgeBaseAccessService.class));

  @Test
  @DisplayName("旧向量任务不能替换当前任务的产物")
  void staleJobCannotPromote() {
    KnowledgeBaseEntity kb = processing();
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(kb));

    assertThatThrownBy(() -> service.activateVectorJobAndUpdateSnapshot(1L, "attempt", "old", 1, "{}"))
        .isInstanceOf(BusinessException.class);
    verify(vectors, never()).deleteByKnowledgeBaseId(1L);
    verify(vectors, never()).deleteOrphanTempVectors(anyLong(), anyString());
  }

  @Test
  @DisplayName("向量数量不完整时不标完成")
  void incompleteJobCannotComplete() {
    KnowledgeBaseEntity kb = processing();
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(kb));
    when(vectors.promoteVectorJob(1L, "job")).thenReturn(1);

    assertThatThrownBy(() -> service.activateVectorJobAndUpdateSnapshot(1L, "attempt", "job", 2, "{}"))
        .isInstanceOf(BusinessException.class);
    assertThat(kb.getVectorStatus()).isEqualTo(VectorStatus.PROCESSING);
  }

  @Test
  @DisplayName("完整向量和快照在收尾时同时完成")
  void completeJobMarksFinished() {
    KnowledgeBaseEntity kb = processing();
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(kb));
    when(vectors.promoteVectorJob(1L, "job")).thenReturn(2);

    service.activateVectorJobAndUpdateSnapshot(1L, "attempt", "job", 2, "{}");

    assertThat(kb.getVectorStatus()).isEqualTo(VectorStatus.COMPLETED);
    assertThat(kb.getChunkCount()).isEqualTo(2);
    assertThat(kb.getVectorAttemptId()).isNull();
    // 晋升前先清理同一知识库下其他任务遗留的临时向量
    verify(vectors).deleteOrphanTempVectors(1L, "job");
  }

  @Test
  @DisplayName("登记任务与接管前清理在同一行锁事务内完成")
  void registrationCleansOrphanVectorsUnderLock() {
    KnowledgeBaseEntity kb = processing();
    kb.setVectorJobId(null);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(kb));

    service.registerVectorJob(1L, "attempt", "job2");

    assertThat(kb.getVectorJobId()).isEqualTo("job2");
    verify(repository).save(kb);
    verify(vectors).deleteOrphanTempVectors(1L, "job2");
  }

  @Test
  @DisplayName("执行权已失效的旧 worker 登记即失败，不触碰任何临时向量")
  void staleWorkerRegistrationRejectsBeforeCleanup() {
    KnowledgeBaseEntity kb = processing();
    kb.setVectorAttemptId("new-attempt");
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(kb));

    assertThatThrownBy(() -> service.registerVectorJob(1L, "old-attempt", "job1"))
        .isInstanceOf(BusinessException.class);
    verify(vectors, never()).deleteOrphanTempVectors(anyLong(), anyString());
    verify(repository, never()).save(kb);
  }

  @Test
  @DisplayName("清理失败时登记事务回滚，不留无主 jobId")
  void registrationRollsBackWhenCleanupFails() {
    KnowledgeBaseEntity kb = processing();
    kb.setVectorJobId(null);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(kb));
    doThrow(new BusinessException(ErrorCode.KNOWLEDGE_BASE_VECTORIZATION_FAILED, "清理失败"))
        .when(vectors).deleteOrphanTempVectors(1L, "job2");

    assertThatThrownBy(() -> service.registerVectorJob(1L, "attempt", "job2"))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  @DisplayName("手动重新向量化拒绝重置 PROCESSING 中的知识库")
  void revectorizeRejectsProcessingKnowledgeBase() {
    KnowledgeBaseEntity kb = processing();
    KnowledgeBaseAccessService access = mock(KnowledgeBaseAccessService.class);
    when(access.requireManageable(1L)).thenReturn(kb);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(kb));
    KnowledgeBasePersistenceService guarded = new KnowledgeBasePersistenceService(
        repository, vectors, mock(KbCategoryService.class), mock(OwnerScope.class), access);

    assertThatThrownBy(() -> guarded.updateVectorStatusToPending(1L))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("正在向量化");
    assertThat(kb.getVectorStatus()).isEqualTo(VectorStatus.PROCESSING);
    verify(repository, never()).save(kb);
  }

  @Test
  @DisplayName("手动重新向量化允许重置已完成或失败的知识库")
  void revectorizeResetsFinishedKnowledgeBase() {
    KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
    kb.setVectorStatus(VectorStatus.FAILED);
    kb.setVectorError("旧错误");
    KnowledgeBaseAccessService access = mock(KnowledgeBaseAccessService.class);
    when(access.requireManageable(1L)).thenReturn(kb);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(kb));
    KnowledgeBasePersistenceService guarded = new KnowledgeBasePersistenceService(
        repository, vectors, mock(KbCategoryService.class), mock(OwnerScope.class), access);

    guarded.updateVectorStatusToPending(1L);

    assertThat(kb.getVectorStatus()).isEqualTo(VectorStatus.PENDING);
    assertThat(kb.getVectorError()).isNull();
    verify(repository).save(kb);
  }

  private KnowledgeBaseEntity processing() {
    KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
    kb.setVectorStatus(VectorStatus.PROCESSING);
    kb.setVectorAttemptId("attempt");
    kb.setVectorJobId("job");
    return kb;
  }
}
