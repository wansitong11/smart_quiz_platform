package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.resume.model.PaperAssetEntity;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

final class PaperAssetSlotSnapshot {
  private PaperAssetSlotSnapshot() {}

  static String of(PaperAssetEntity asset, ObjectMapper mapper) {
    Map<String, Object> snapshot = new LinkedHashMap<>();
    snapshot.put("page_id", asset.getPageId());
    snapshot.put("kind", asset.getKind());
    snapshot.put("role", asset.getRole());
    snapshot.put("anchor_line", asset.getAnchorLine());
    String text = asset.getAnchorText();
    snapshot.put("anchor_text", text == null ? null : text.trim().replaceAll("\\s+", " "));
    if (asset.getRectJson() == null) {
      snapshot.put("rect_json", null);
    } else {
      List<BigDecimal> rect = mapper.readValue(asset.getRectJson(), new TypeReference<>() {});
      if (rect.size() != 4 || rect.stream().anyMatch(value -> value == null)) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "素材坐标无效");
      }
      snapshot.put("rect_json", rect.stream().map(value -> value.setScale(1, RoundingMode.HALF_UP)).toList());
    }
    if ("OPTION_ROW".equals(asset.getKind())) {
      snapshot.put("option_count", asset.getOptionCount());
      snapshot.put("layout", asset.getLayout());
    }
    return mapper.writeValueAsString(snapshot);
  }
}
