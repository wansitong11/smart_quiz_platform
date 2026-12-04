package interview.guide.modules.knowledgebase.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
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

  private KnowledgeBaseEntity processing() {
    KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
    kb.setVectorStatus(VectorStatus.PROCESSING);
    kb.setVectorAttemptId("attempt");
    kb.setVectorJobId("job");
    return kb;
  }
}
