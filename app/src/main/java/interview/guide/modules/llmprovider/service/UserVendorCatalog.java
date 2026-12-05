package interview.guide.modules.llmprovider.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.VendorModelOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 用户自配模型的厂商白名单目录。
 *
 * <p>baseUrl 全部由服务端硬编码，用户只能选厂商、填模型名和 Key，不能提交任意地址；
 * 连通性测试的目标地址也只从这张表取，从源头杜绝把请求打到内网地址。
 */
@Component
public class UserVendorCatalog {

  /** MiniMax 拒绝 temperature=0，连通性测试保底给一个最小非零值。 */
  public static final double MINIMAX_TEMPERATURE_FLOOR = 0.01;

  /** Kimi 要求温度为 1.0，连通性测试沿用该值，避免被判参数非法。 */
  public static final double KIMI_TEST_TEMPERATURE = 1.0;

  /** 关思考链的参数风格，不同厂商字段名不一样。 */
  public enum ThinkingStyle {
    /** 百炼兼容模式：顶层 enable_thinking。 */
    DASHSCOPE_ENABLE_THINKING,
    /** 智谱：thinking.type = disabled。 */
    ZHIPU_THINKING,
    /** 硅基流动等平台转发 Qwen3：仅 Qwen3 系列需要顶层 enable_thinking。 */
    QWEN_ENABLE_THINKING,
    /** 无需关思考链。 */
    NONE
  }

  /**
   * 厂商预设。除模型名与 Key 外的字段都是服务端固定值。
   */
  public record VendorPreset(
      String code,
      String name,
      String baseUrl,
      boolean supportsText,
      boolean supportsVision,
      List<VendorModelOption> textModels,
      List<VendorModelOption> visionModels,
      ThinkingStyle thinkingStyle,
      /** 连通性测试使用的温度；null 表示不下发该字段，交给厂商默认值。 */
      Double defaultTemperature) {

    /**
     * 按厂商差异往请求体里补温度和关思考链参数。
     *
     * @param body 已含 model / messages / max_tokens 的请求体，原地补齐
     */
    public void applyRequestParams(Map<String, Object> body, String modelName) {
      if (defaultTemperature != null) {
        body.put("temperature", defaultTemperature);
      }
      switch (thinkingStyle) {
        case DASHSCOPE_ENABLE_THINKING -> body.put("enable_thinking", false);
        case QWEN_ENABLE_THINKING -> {
          if (modelName != null && modelName.toLowerCase(Locale.ROOT).contains("qwen3")) {
            body.put("enable_thinking", false);
          }
        }
        case ZHIPU_THINKING -> body.put("thinking", Map.of("type", "disabled"));
        case NONE -> {
        }
      }
    }
  }

  /** 保持插入顺序，前端下拉按这张表的顺序展示。 */
  private final List<VendorPreset> orderedVendors = new ArrayList<>();
  private final Map<String, VendorPreset> vendorsByCode = new LinkedHashMap<>();

  public UserVendorCatalog() {
    List<VendorModelOption> dashscopeTextModels = List.of(
        new VendorModelOption("qwen3.8-flash", "Qwen3.8 Flash（推荐·极速）"),
        new VendorModelOption("qwen3.7-plus", "Qwen3.7 Plus（均衡）"),
        new VendorModelOption("qwen3.7-flash", "Qwen3.7 Flash（经济）"),
        new VendorModelOption("qwen4-max", "Qwen4 Max（旗舰）"));
    List<VendorModelOption> dashscopeVisionModels = List.of(
        new VendorModelOption("qwen3.8-flash", "Qwen3.8 Flash（推荐）"),
        new VendorModelOption("qwen3.7-plus", "Qwen3.7 Plus（均衡）"),
        new VendorModelOption("qwen3.7-flash", "Qwen3.7 Flash（经济）"),
        new VendorModelOption("qwen3.8-omni-flash", "Qwen3.8 Omni Flash（全模态）"));
    register(new VendorPreset("dashscope", "阿里云百炼",
        "https://dashscope.aliyuncs.com/compatible-mode/v1", true, true,
        dashscopeTextModels, dashscopeVisionModels,
        ThinkingStyle.DASHSCOPE_ENABLE_THINKING, null));

    List<VendorModelOption> deepseekTextModels = List.of(
        new VendorModelOption("deepseek-flash", "DeepSeek Flash（推荐·快速）"),
        new VendorModelOption("deepseek-v4-pro", "DeepSeek V4 Pro（深度推理）"),
        new VendorModelOption("deepseek-v4-flash", "DeepSeek V4 Flash（兼容旧名）"));
    List<VendorModelOption> deepseekVisionModels = List.of(
        new VendorModelOption("deepseek-flash", "DeepSeek Flash（原生多模态）"));
    register(new VendorPreset("deepseek", "DeepSeek",
        "https://api.deepseek.com", true, true,
        deepseekTextModels, deepseekVisionModels, ThinkingStyle.NONE, null));

    List<VendorModelOption> zhipuTextModels = List.of(
        new VendorModelOption("glm-5.3-flash", "GLM-5.3 Flash（推荐·多模态普惠）"),
        new VendorModelOption("glm-5.3-flashx", "GLM-5.3 FlashX（高速）"),
        new VendorModelOption("glm-5.4", "GLM-5.4（旗舰）"),
        new VendorModelOption("glm-5.3", "GLM-5.3"),
        new VendorModelOption("glm-4.7-flash", "GLM-4.7 Flash（免费）"));
    List<VendorModelOption> zhipuVisionModels = List.of(
        new VendorModelOption("glm-5.3-flash", "GLM-5.3 Flash（推荐）"),
        new VendorModelOption("glm-5v-turbo", "GLM-5V Turbo（视觉专精）"),
        new VendorModelOption("glm-5.4", "GLM-5.4（旗舰）"),
        new VendorModelOption("glm-4.6v-flash", "GLM-4.6V Flash（免费）"));
    // 智谱主站与 Coding Plan 只是入口域名不同，模型与参数完全一致
    register(new VendorPreset("zhipu", "智谱 AI",
        "https://open.bigmodel.cn/api/paas/v4", true, true,
        zhipuTextModels, zhipuVisionModels, ThinkingStyle.ZHIPU_THINKING, null));
    register(new VendorPreset("zhipu-coding", "智谱 AI · Coding Plan",
        "https://open.bigmodel.cn/api/coding/paas/v4", true, true,
        zhipuTextModels, zhipuVisionModels, ThinkingStyle.ZHIPU_THINKING, null));

    List<VendorModelOption> siliconflowTextModels = List.of(
        new VendorModelOption("Qwen/Qwen3-14B", "Qwen3-14B（推荐·低成本）"),
        new VendorModelOption("Qwen/Qwen3-8B", "Qwen3-8B（免费）"),
        new VendorModelOption("deepseek-ai/DeepSeek-V4-Flash", "DeepSeek-V4-Flash"),
        new VendorModelOption("deepseek-ai/DeepSeek-V3.2", "DeepSeek-V3.2"));
    List<VendorModelOption> siliconflowVisionModels = List.of(
        new VendorModelOption("Qwen/Qwen3-VL-8B-Instruct", "Qwen3-VL-8B"),
        new VendorModelOption("Qwen/Qwen2.5-VL-72B-Instruct", "Qwen2.5-VL-72B（高精度）"));
    register(new VendorPreset("siliconflow", "硅基流动",
        "https://api.siliconflow.cn/v1", true, true,
        siliconflowTextModels, siliconflowVisionModels,
        ThinkingStyle.QWEN_ENABLE_THINKING, null));

    List<VendorModelOption> kimiModels = List.of(
        new VendorModelOption("kimi-k3.1-pro-highspeed", "Kimi K3.1 Pro HighSpeed（推荐·高速）"),
        new VendorModelOption("kimi-k3.1-pro", "Kimi K3.1 Pro（旗舰多模态）"),
        new VendorModelOption("kimi-k3", "Kimi K3"));
    register(new VendorPreset("kimi", "Kimi / Moonshot",
        "https://api.moonshot.cn/v1", true, true,
        kimiModels, kimiModels, ThinkingStyle.NONE, KIMI_TEST_TEMPERATURE));

    List<VendorModelOption> minimaxModels = List.of(
        new VendorModelOption("MiniMax-M3.1-Flash", "MiniMax-M3.1 Flash（推荐·高性价比）"),
        new VendorModelOption("MiniMax-M4", "MiniMax-M4（旗舰多模态）"),
        new VendorModelOption("MiniMax-M3", "MiniMax-M3"));
    register(new VendorPreset("minimax", "MiniMax",
        "https://api.minimaxi.com/v1", true, true,
        minimaxModels, minimaxModels, ThinkingStyle.NONE, MINIMAX_TEMPERATURE_FLOOR));
  }

  private void register(VendorPreset preset) {
    orderedVendors.add(preset);
    vendorsByCode.put(preset.code(), preset);
  }

  public List<VendorPreset> listVendors() {
    return List.copyOf(orderedVendors);
  }

  public Optional<VendorPreset> findVendor(String vendorCode) {
    if (vendorCode == null || vendorCode.isBlank()) {
      return Optional.empty();
    }
    return Optional.ofNullable(vendorsByCode.get(vendorCode.trim().toLowerCase(Locale.ROOT)));
  }

  /**
   * 校验厂商在白名单内；未知厂商直接拒绝，避免用户自带 baseUrl 造成 SSRF。
   */
  public VendorPreset requireVendor(String vendorCode) {
    return findVendor(vendorCode).orElseThrow(() ->
        new BusinessException(ErrorCode.BAD_REQUEST,
            "厂商 '" + vendorCode + "' 不在支持的白名单内"));
  }
}
