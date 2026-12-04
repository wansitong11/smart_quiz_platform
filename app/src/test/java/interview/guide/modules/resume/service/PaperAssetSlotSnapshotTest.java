package interview.guide.modules.resume.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import interview.guide.common.exception.BusinessException;
import interview.guide.modules.resume.model.PaperAssetEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class PaperAssetSlotSnapshotTest {
  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  @DisplayName("空白和坐标格式规范化后快照一致")
  void normalizesTextAndCoordinates() {
    PaperAssetEntity first = new PaperAssetEntity();
    first.setPageId(1L);
    first.setKind("FIGURE");
    first.setAnchorText(" 题目  图片 ");
    first.setRectJson("[1.01,2,3,4]");
    PaperAssetEntity second = new PaperAssetEntity();
    second.setPageId(1L);
    second.setKind("FIGURE");
    second.setAnchorText("题目 图片");
    second.setRectJson("[1.0,2.0,3.0,4.0]");

    assertThat(PaperAssetSlotSnapshot.of(first, mapper))
        .isEqualTo(PaperAssetSlotSnapshot.of(second, mapper));
    second.setPageId(2L);
    assertThat(PaperAssetSlotSnapshot.of(first, mapper))
        .isNotEqualTo(PaperAssetSlotSnapshot.of(second, mapper));
  }

  @Test
  @DisplayName("非法坐标不能作为槽位快照")
  void rejectsInvalidGeometry() {
    PaperAssetEntity asset = new PaperAssetEntity();
    asset.setRectJson("[1,2,3]");
    assertThatThrownBy(() -> PaperAssetSlotSnapshot.of(asset, mapper))
        .isInstanceOf(BusinessException.class);
  }
}
