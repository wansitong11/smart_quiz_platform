package interview.guide.modules.llmprovider.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.modules.llmprovider.service.UserVendorCatalog.VendorPreset;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("用户自配模型厂商白名单目录")
class UserVendorCatalogTest {

  private static final List<String> EXPECTED_VENDOR_CODES = List.of(
      "dashscope", "deepseek", "zhipu", "zhipu-coding", "siliconflow", "kimi", "minimax");

  private UserVendorCatalog catalog;

  @BeforeEach
  void setUp() {
    catalog = new UserVendorCatalog();
  }

  @Test
  @DisplayName("白名单包含 7 个国内主流厂商预设")
  void listsAllSupportedVendors() {
    assertThat(catalog.listVendors()).hasSize(7);
    assertThat(catalog.listVendors())
        .extracting(VendorPreset::code)
        .containsExactlyElementsOf(EXPECTED_VENDOR_CODES);
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "dashscope", "deepseek", "zhipu", "zhipu-coding", "siliconflow", "kimi", "minimax"})
  @DisplayName("每个厂商地址都是官方 HTTPS 且不是内网地址")
  void everyVendorUsesOfficialHttpsPublicAddress(String vendorCode) throws UnknownHostException {
    VendorPreset vendor = catalog.requireVendor(vendorCode);

    URI uri = URI.create(vendor.baseUrl());
    assertThat(uri.getScheme()).isEqualTo("https");
    assertThat(uri.getHost()).isNotBlank();

    // 地址过滤器会拦掉这些 host，白名单本身就不该出现它们
    assertThat(uri.getHost())
        .doesNotStartWith("localhost")
        .doesNotStartWith("127.")
        .doesNotStartWith("10.")
        .doesNotStartWith("192.168.")
        .doesNotContain("169.254.")
        .doesNotStartWith("172.16.")
        .doesNotStartWith("172.17.")
        .doesNotStartWith("198.18.")
        .doesNotStartWith("198.19.");
  }

  @Test
  @DisplayName("全部预设同时支持文字与识图")
  void everyVendorSupportsTextAndVision() {
    assertThat(catalog.listVendors())
        .allSatisfy(vendor -> {
          assertThat(vendor.supportsText()).isTrue();
          assertThat(vendor.supportsVision()).isTrue();
          assertThat(vendor.textModels()).isNotEmpty();
          assertThat(vendor.visionModels()).isNotEmpty();
        });
  }

  @Test
  @DisplayName("每个预设的模型清单都有 id 与中文说明")
  void everyModelOptionHasIdAndLabel() {
    assertThat(catalog.listVendors()).allSatisfy(vendor -> {
      assertThat(vendor.textModels())
          .allSatisfy(option -> {
            assertThat(option.id()).isNotBlank();
            assertThat(option.label()).isNotBlank();
          });
      assertThat(vendor.visionModels())
          .allSatisfy(option -> {
            assertThat(option.id()).isNotBlank();
            assertThat(option.label()).isNotBlank();
          });
    });
  }

  @Test
  @DisplayName("厂商名与地址不重复暴露用户可编辑的自定义入口")
  void vendorNamesAreUnique() {
    assertThat(catalog.listVendors())
        .extracting(VendorPreset::name)
        .doesNotHaveDuplicates();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "   ", "openai", "local-llm", "http-evil"})
  @DisplayName("未知或空白厂商一律拒绝，杜绝自带 baseUrl")
  void rejectsUnknownVendor(String vendorCode) {
    assertThatThrownBy(() -> catalog.requireVendor(vendorCode))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("不在支持的白名单内");
    assertThat(catalog.findVendor(vendorCode)).isEmpty();
  }

  @Test
  @DisplayName("厂商编码大小写与首尾空格都能命中，避免前端大小写差异导致保存失败")
  void vendorCodeLookupIsLenientButStillWhitelisted() {
    assertThat(catalog.requireVendor("  DashScope ").code()).isEqualTo("dashscope");
    assertThat(catalog.findVendor(null)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"dashscope", "deepseek", "zhipu", "zhipu-coding",
      "siliconflow", "kimi", "minimax"})
  @DisplayName("关思考链参数按厂商风格下发，MiniMax 与 Kimi 温度不越界")
  void appliesVendorSpecificRequestParams(String vendorCode) {
    VendorPreset vendor = catalog.requireVendor(vendorCode);
    Map<String, Object> body = new LinkedHashMap<>();
    String modelName = vendor.textModels().get(0).id();
    body.put("model", modelName);

    vendor.applyRequestParams(body, modelName);

    switch (vendor.thinkingStyle()) {
      case DASHSCOPE_ENABLE_THINKING -> assertThat(body).containsEntry("enable_thinking", false);
      case ZHIPU_THINKING ->
          assertThat(body).containsEntry("thinking", Map.of("type", "disabled"));
      case NONE -> assertThat(body).doesNotContainKey("enable_thinking")
          .doesNotContainKey("thinking");
    }

    Object temperature = body.get("temperature");
    if (temperature instanceof Double value) {
      assertThat(value).isGreaterThan(0.0);
    }
    if ("minimax".equals(vendorCode)) {
      assertThat((Double) temperature).isEqualTo(UserVendorCatalog.MINIMAX_TEMPERATURE_FLOOR);
    }
    if ("kimi".equals(vendorCode)) {
      assertThat((Double) temperature).isEqualTo(UserVendorCatalog.KIMI_TEST_TEMPERATURE);
    }
  }

  @Test
  @DisplayName("硅基流动只对 Qwen3 系列关思考链，DeepSeek 系列不加该参数")
  void siliconflowOnlyDisablesThinkingForQwen3() {
    VendorPreset vendor = catalog.requireVendor("siliconflow");

    Map<String, Object> qwenBody = new LinkedHashMap<>();
    vendor.applyRequestParams(qwenBody, "Qwen/Qwen3-14B");
    assertThat(qwenBody).containsEntry("enable_thinking", false);

    Map<String, Object> deepseekBody = new LinkedHashMap<>();
    vendor.applyRequestParams(deepseekBody, "deepseek-ai/DeepSeek-V4-Flash");
    assertThat(deepseekBody).doesNotContainKey("enable_thinking");

    Map<String, Object> nullModelBody = new LinkedHashMap<>();
    vendor.applyRequestParams(nullModelBody, null);
    assertThat(nullModelBody).doesNotContainKey("enable_thinking");
  }
}
