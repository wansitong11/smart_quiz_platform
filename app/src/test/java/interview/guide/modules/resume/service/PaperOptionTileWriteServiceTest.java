package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.resume.model.PaperAssetEntity;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("选项切片内容证明与保留")
class PaperOptionTileWriteServiceTest {
  private final PaperAssetRepository assets = mock(PaperAssetRepository.class);
  private final ResumeRepository papers = mock(ResumeRepository.class);
  private final FileStorageService storage = mock(FileStorageService.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final TransactionalExecutor transactions = mock(TransactionalExecutor.class);
  private final PaperOptionTileWriteService service =
      new PaperOptionTileWriteService(assets, papers, storage, jdbc, transactions);

  @BeforeEach
  void setup() {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setOwnerId(42L);
    when(papers.findByIdForUpdate(1L)).thenReturn(Optional.of(paper));
    when(transactions.callRequiresNew(any())).thenAnswer(invocation ->
        invocation.<Supplier<?>>getArgument(0).get());
    when(storage.sha256Hex(any())).thenReturn("digest");
  }

  @Test
  @DisplayName("同摘要同长度的活动切片直接复用且不再上传")
  void activeSameContentIsIdempotent() {
    PaperAssetEntity existing = tile();
    when(assets.findByPaperIdAndAssetKeyAndStatus(1L, "parent:A", "ACTIVE"))
        .thenReturn(Optional.of(existing));

    assertThat(save()).isSameAs(existing);

    verify(storage, never()).uploadBytesAtKey(anyString(), any(), anyString(), anyString());
    verify(assets, never()).save(any());
    verify(jdbc, never()).update(anyString(), any(Object[].class));
  }

  @ParameterizedTest
  @ValueSource(strings = {"digest", "length", "legacy", "parent", "attempt"})
  @DisplayName("活动切片内容不符或旧行无证明时保留原行和对象")
  void refusesUnprovenActiveContent(String mismatch) {
    PaperAssetEntity existing = tile();
    switch (mismatch) {
      case "digest" -> existing.setContentSha256("different");
      case "length" -> existing.setContentLength(2L);
      case "legacy" -> existing.setContentSha256(null);
      case "parent" -> existing.setParentKey("other");
      case "attempt" -> existing.setSourceAttemptId("old");
      default -> throw new IllegalArgumentException(mismatch);
    }
    when(assets.findByPaperIdAndAssetKeyAndStatus(1L, "parent:A", "ACTIVE"))
        .thenReturn(Optional.of(existing));

    assertThatThrownBy(this::save).isInstanceOf(BusinessException.class);

    assertThat(existing.getStorageKey()).isEqualTo("old-object");
    verify(storage, never()).uploadBytesAtKey(anyString(), any(), anyString(), anyString());
    verify(storage, never()).deleteIfExists(anyString());
    verify(assets, never()).save(any());
  }

  @Test
  @DisplayName("同键孤儿不复活不重插也不上传")
  void orphanKeyIsNeverReused() {
    PaperAssetEntity orphan = tile();
    orphan.setStatus("ORPHANED");
    when(assets.findByPaperIdAndAssetKey(1L, "parent:A")).thenReturn(Optional.of(orphan));

    assertThatThrownBy(this::save).isInstanceOf(BusinessException.class);

    assertThat(orphan.getStatus()).isEqualTo("ORPHANED");
    verify(storage, never()).uploadBytesAtKey(anyString(), any(), anyString(), anyString());
    verify(assets, never()).save(any());
  }

  @Test
  @DisplayName("软标只影响未保留的活动切片并保留既有孤儿原因")
  void softMarksOnlyObsoleteActiveTiles() {
    PaperAssetEntity removed = tile();
    PaperAssetEntity retained = tile();
    retained.setAssetKey("parent:B");
    PaperAssetEntity orphan = tile();
    orphan.setStatus("ORPHANED");
    orphan.setOrphanReason("PAGE_DELETED");
    when(assets.findByPaperIdAndParentKeyAndKindOrderByIdAsc(1L, "parent", "OPTION_ITEM"))
        .thenReturn(List.of(removed, retained, orphan));

    service.supersedeExcept(1L, "parent", List.of("parent:B"));

    assertThat(removed.getStatus()).isEqualTo("ORPHANED");
    assertThat(removed.getOrphanReason()).isEqualTo("SUPERSEDED");
    assertThat(retained.getStatus()).isEqualTo("ACTIVE");
    assertThat(orphan.getOrphanReason()).isEqualTo("PAGE_DELETED");
    verify(assets).saveAll(List.of(removed));
    verify(assets, never()).deleteAllInBatch(any());
    verify(storage, never()).deleteIfExists(anyString());
  }

  @Test
  @DisplayName("旧父行已软标时切线更新不保存旧实体，不能复活素材")
  void staleParentOffsetsCannotResurrectAsset() {
    service.updateCutOffsets(1L, "parent", "attempt", "0.5");

    verify(assets, never()).save(any());
  }

  @Test
  @DisplayName("切线更新只修改锁内查询的活动父行")
  void offsetsUpdateCurrentParentOnly() {
    parent();

    service.updateCutOffsets(1L, "parent", "attempt", "0.5");

    var current = assets.findByPaperIdAndAssetKeyAndStatus(1L, "parent", "ACTIVE").orElseThrow();
    assertThat(current.getCutOffsets()).isEqualTo("0.5");
    assertThat(current.getStatus()).isEqualTo("ACTIVE");
    verify(assets).save(current);
  }

  @Test
  @DisplayName("父素材候选未发布或未验证时不登记不上传")
  void missingPublishedParentOnlyReports() {
    parent();

    assertThatThrownBy(this::save).isInstanceOf(BusinessException.class);

    verify(jdbc, never()).update(anyString(), any(Object[].class));
    verify(storage, never()).uploadBytesAtKey(anyString(), any(), anyString(), anyString());
  }

  @Test
  @DisplayName("先登记再上传并原子发布带摘要长度的新切片")
  void registersUploadsAndPublishes() throws Exception {
    publishedParent();
    when(assets.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    PaperAssetEntity saved = save();

    assertThat(saved.getContentSha256()).isEqualTo("digest");
    assertThat(saved.getContentLength()).isEqualTo(1L);
    assertThat(saved.getPageId()).isEqualTo(11L);
    assertThat(saved.getStatus()).isEqualTo("ACTIVE");
    var order = inOrder(jdbc, storage, assets);
    order.verify(jdbc).update(startsWith("INSERT"), any(Object[].class));
    order.verify(storage).uploadBytesAtKey(eq("new-object"), any(), eq("image/jpeg"), eq("digest"));
    order.verify(jdbc).update(startsWith("UPDATE paper_recognition_object_candidates SET state = 'UPLOADED'"),
        any(Object[].class));
    order.verify(assets).save(any());
    order.verify(jdbc).update(startsWith("UPDATE paper_recognition_object_candidates SET state = 'PUBLISHED'"),
        any(Object[].class));
  }

  @Test
  @DisplayName("上传或读回失败时不发布资源并保留候选")
  void uploadFailureNeverPublishes() throws Exception {
    publishedParent();
    doThrow(new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED))
        .when(storage).uploadBytesAtKey(anyString(), any(), anyString(), anyString());

    assertThatThrownBy(this::save).isInstanceOf(BusinessException.class);

    verify(assets, never()).save(any());
    verify(storage, never()).deleteIfExists(anyString());
    verify(jdbc, never()).update(startsWith("UPDATE paper_recognition_object_candidates SET state = 'PUBLISHED'"),
        any(Object[].class));
  }

  private void parent() {
    PaperAssetEntity parent = new PaperAssetEntity();
    parent.setPaperId(1L);
    parent.setPageNo(1);
    parent.setPageId(11L);
    parent.setAssetKey("parent");
    parent.setKind("OPTION_ROW");
    parent.setSourceAttemptId("attempt");
    parent.setStorageKey("parent-object");
    when(assets.findByPaperIdAndAssetKeyAndStatus(1L, "parent", "ACTIVE"))
        .thenReturn(Optional.of(parent));
  }

  private void publishedParent() throws Exception {
    parent();
    when(storage.generateStorageKey(anyString(), anyString(), anyString())).thenReturn("new-object");
    when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
    when(jdbc.query(anyString(), any(RowMapper.class), eq("parent-object"), eq(1L), eq("attempt")))
        .thenAnswer(invocation -> {
          ResultSet result = mock(ResultSet.class);
          when(result.getString(1)).thenReturn("task");
          when(result.getString(2)).thenReturn("recognition-attempt");
          when(result.getLong(3)).thenReturn(42L);
          return List.of(invocation.<RowMapper<?>>getArgument(1).mapRow(result, 0));
        });
  }

  private PaperAssetEntity save() {
    return service.save(1L, 1, "parent:A", "parent", new byte[] {1}, 0, 0, "attempt");
  }

  private PaperAssetEntity tile() {
    PaperAssetEntity tile = new PaperAssetEntity();
    tile.setAssetKey("parent:A");
    tile.setKind("OPTION_ITEM");
    tile.setParentKey("parent");
    tile.setSourceAttemptId("attempt");
    tile.setStorageKey("old-object");
    tile.setContentSha256("digest");
    tile.setContentLength(1L);
    return tile;
  }
}
