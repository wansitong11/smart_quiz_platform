package interview.guide.modules.llmprovider.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 用户自配模型 Key（BYOK）相关 DTO。字段名与前端保持一致。
 */
public final class UserByokModelDtos {

  private UserByokModelDtos() {
  }

  /** 下拉可选模型项。 */
  public record VendorModelOption(String id, String label) {
  }

  /** 厂商预设。baseUrl 由服务端固定，前端只读，避免用户提交任意地址。 */
  public record VendorPresetDTO(
      String code, String name, String baseUrl,
      boolean supportsText, boolean supportsVision,
      List<VendorModelOption> textModels, List<VendorModelOption> visionModels) {
  }

  /** 单个模态槽位的展示态。只回脱敏 Key，绝不回明文。 */
  public record UserModelSlotDTO(
      String modality, String vendorCode, String vendorName, String modelName,
      String maskedApiKey, boolean configured, boolean enabled, LocalDateTime updatedAt) {
  }

  public record UserByokModelsResponse(
      boolean allowPlatformFallback, List<VendorPresetDTO> vendors,
      UserModelSlotDTO text, UserModelSlotDTO vision) {
  }

  /** 保存某个模态的自配模型。apiKey 留空表示沿用已保存的 Key（仅改模型名或开关）。 */
  public record UpsertUserModelRequest(
      @NotBlank String vendorCode,
      @NotBlank @Size(max = 128) String modelName,
      @Size(max = 512) String apiKey,
      /** 识图槽位复用文字槽位的 Key；要求两个槽位同厂商。 */
      Boolean reuseTextKey,
      Boolean enabled) {
  }

  /** 连通性测试入参。全部留空表示用当前已保存的配置直接测。 */
  public record TestUserModelRequest(
      String vendorCode, String modelName, String apiKey, Boolean reuseTextKey) {
  }

  public record PlatformFallbackDTO(boolean allowPlatformFallback) {
  }
}
