package interview.guide.modules.resume.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.Mockito.when;

import interview.guide.modules.resume.model.PaperAssetEntity;
import interview.guide.modules.resume.repository.PaperPageRepository;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PaperAssetAdapterTest {

  @Mock
  private PaperAssetService assetService;
  @Mock
  private PaperPageRepository pageRepository;
  @Mock
  private PageImageNormalizer imageNormalizer;

  private PaperAssetAdapter adapter;

  @BeforeEach
  void setUp() {
    adapter = new PaperAssetAdapter(assetService, pageRepository, imageNormalizer);
  }

  @Test
  void gradingReadUsesAnyStatusAndNormalizesForVision() {
    PaperAssetEntity entity = new PaperAssetEntity();
    entity.setAssetKey("a1");
    entity.setKind("FIGURE");
    entity.setRole("STEM");
    entity.setStorageKey("storage-1");
    when(assetService.findAny(10L, "a1")).thenReturn(Optional.of(entity));
    when(assetService.download(entity)).thenReturn(new byte[]{1, 2});
    when(imageNormalizer.prepareForVision(new byte[]{1, 2})).thenReturn(new byte[]{9});

    var asset = adapter.findForGrading(10L, "a1").orElseThrow();

    assertThat(asset.key()).isEqualTo("a1");
    assertArrayEquals(new byte[]{9}, asset.bytes());
  }
}
