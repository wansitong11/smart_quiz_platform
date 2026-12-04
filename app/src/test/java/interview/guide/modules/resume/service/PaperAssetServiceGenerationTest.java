package interview.guide.modules.resume.service;

import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.common.exception.BusinessException;
import interview.guide.modules.resume.document.AssetKind;
import interview.guide.modules.resume.document.AssetRole;
import interview.guide.modules.resume.document.DocAsset;
import interview.guide.modules.resume.model.PaperAssetEntity;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("页资源代次写入")
class PaperAssetServiceGenerationTest {

  private final PaperAssetRepository repository = mock(PaperAssetRepository.class);
  private final FileStorageService storageService = mock(FileStorageService.class);
  private final PaperInputObjectService inputObjects = mock(PaperInputObjectService.class);
  private final PaperRecognitionObjectService recognitionObjects =
      mock(PaperRecognitionObjectService.class);
  private final PaperAssetService service =
      new PaperAssetService(repository, storageService, inputObjects,
          recognitionObjects, mock(PaperOptionTileWriteService.class));

  @Test
  @DisplayName("正常读取只查询活动素材，审计查询保留孤儿")
  void normalReadsUseActiveScope() {
    PaperAssetEntity active = new PaperAssetEntity();
    active.setAssetKey("active");
    PaperAssetEntity orphan = new PaperAssetEntity();
    orphan.setAssetKey("orphan");
    orphan.setStatus("ORPHANED");
    when(repository.findByPaperIdAndStatusOrderByIdAsc(1L, "ACTIVE")).thenReturn(List.of(active));
    when(repository.findByPaperIdAndAssetKeyAndStatus(1L, "orphan", "ACTIVE"))
        .thenReturn(Optional.empty());
    when(repository.findByPaperIdOrderByIdAsc(1L)).thenReturn(List.of(active, orphan));

    assertThat(service.list(1L)).containsExactly(active);
    assertThat(service.find(1L, "orphan")).isEmpty();
    assertThat(repository.findByPaperIdOrderByIdAsc(1L)).containsExactly(active, orphan);
  }

  @Test
  @DisplayName("不同识别代次生成不同 assetKey 且不覆盖旧资源")
  void differentAttemptsCreateDifferentAssetKeys() {
    when(storageService.sha256Hex(any())).thenReturn("digest");
    when(recognitionObjects.uploadAsset(any(), anyInt(),
        anyString(), anyString(), any(), anyString(), anyString(), any()))
        .thenReturn("stored-key");

    DocAsset asset = new DocAsset(
        "p1a4", AssetKind.OPTION_ROW, AssetRole.OPTIONS,
        new byte[] {1, 2, 3}, "A.", "1x4", 4, null,
        new double[] {0.1, 0.2, 0.8, 0.1}, 100, 20);

    PaperAssetService.PageAssetWriteResult first =
        service.prepareRecognitionGeneration(1L, 1, List.of(asset), "task", "execution",
            42L, "attempt-one");
    PaperAssetService.PageAssetWriteResult second =
        service.prepareRecognitionGeneration(1L, 1, List.of(asset), "task", "execution",
            42L, "attempt-two");

    assertThat(first.originalKeyToVersionedKey().get("p1a4"))
        .isEqualTo("p1a4@attemptone");
    assertThat(second.originalKeyToVersionedKey().get("p1a4"))
        .isEqualTo("p1a4@attempttwo");
    assertThat(first.entities()).extracting(PaperAssetEntity::getSourceAttemptId)
        .containsExactly("attempt-one");
    assertThat(second.entities()).extracting(PaperAssetEntity::getSourceAttemptId)
        .containsExactly("attempt-two");
    verify(repository, never()).delete(any());
    assertThat(first.entities()).extracting(PaperAssetEntity::getContentSha256)
        .containsExactly("digest");
    assertThat(first.entities()).extracting(PaperAssetEntity::getContentLength)
        .containsExactly(3L);
  }

  @Test
  @DisplayName("输入素材必须有内容证明，不能写入没有字节的占位素材")
  void inputAssetsRequireBytesAndStoreProof() {
    DocAsset empty = new DocAsset("figure", AssetKind.FIGURE, AssetRole.STEM,
        null, null, null, null, null, null, 1, 1);
    assertThatThrownBy(() -> service.prepareInputGeneration(1L, 1, List.of(empty), "task", "attempt"))
        .isInstanceOf(BusinessException.class);
    verify(inputObjects, never()).uploadAsset(any(), anyString(), anyString(), anyString(), any());

    when(inputObjects.uploadAsset(any(), anyString(), anyString(), anyString(), any())).thenReturn("key");
    when(storageService.sha256Hex(any())).thenReturn("digest");
    DocAsset valid = new DocAsset("figure", AssetKind.FIGURE, AssetRole.STEM,
        new byte[] {1, 2}, null, null, null, null, null, 1, 1);
    var result = service.prepareInputGeneration(1L, 1, List.of(valid), "task", "attempt");
    assertThat(result.entities()).singleElement().satisfies(asset -> {
      assertThat(asset.getContentSha256()).isEqualTo("digest");
      assertThat(asset.getContentLength()).isEqualTo(2L);
    });
  }

  @Test
  @DisplayName("失败代次无法证明未发布时只报告不改行不删对象")
  void attemptCleanupOnlyReports() {
    PaperAssetEntity active = new PaperAssetEntity();
    PaperAssetEntity orphan = new PaperAssetEntity();
    orphan.setStatus("ORPHANED");
    orphan.setOrphanReason("PAGE_DELETED");
    when(repository.findByPaperIdAndSourceAttemptIdOrderByIdAsc(1L, "attempt"))
        .thenReturn(List.of(active, orphan));

    service.deleteBySourceAttemptId(1L, "attempt");

    assertThat(active.getStatus()).isEqualTo("ACTIVE");
    assertThat(orphan.getOrphanReason()).isEqualTo("PAGE_DELETED");
    verify(repository, never()).deleteAllInBatch(any());
    verify(storageService, never()).deleteIfExists(any());
  }
}
