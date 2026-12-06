package interview.guide.modules.llmprovider.service;

import interview.guide.common.ai.ApiPathResolver;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.TestUserModelRequest;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UpsertUserModelRequest;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UserByokModelsResponse;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UserModelSlotDTO;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.VendorPresetDTO;
import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.model.UserAiModelConfigEntity;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.UserAiModelConfigRepository;
import interview.guide.modules.llmprovider.service.UserVendorCatalog.VendorPreset;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.http.client.InetAddressFilter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;

/**
 * 用户自配模型 Key（BYOK）的读写与连通性测试。
 *
 * <p>安全不变量（改动前务必通读）：
 * <ul>
 *   <li>厂商只能取 {@link UserVendorCatalog} 白名单，baseUrl 由服务端固定，用户不能提交地址；</li>
 *   <li>Key 只以密文入库，对外只回脱敏值，任何日志与错误信息都不含明文；</li>
 *   <li>识图复用文字 Key 必须同厂商，避免把 A 厂商密钥发给 B 厂商；</li>
 *   <li>切换厂商但不重新填 Key 会被拒绝，避免把旧厂商密钥错发给新厂商；</li>
 *   <li>连通性测试只允许公网地址，且不加事务（禁止在数据库事务内发外部 HTTP）。</li>
 * </ul>
 */
@Slf4j
@Service
public class UserByokModelService {

  /** 连通性测试用的 1x1 PNG，够厂商校验多模态入参格式，不产生实际视觉开销。 */
  static final String TEST_IMAGE_BASE64 =
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFAAH/q842iQAAAABJRU5ErkJggg==";

  private static final int MAX_MODEL_NAME_LENGTH = 128;
  private static final int MAX_ERROR_MESSAGE_LENGTH = 200;
  private static final int TEST_MAX_TOKENS = 16;
  private static final String TEXT_TEST_PROMPT = "Reply with OK only.";
  private static final String VISION_TEST_PROMPT = "Reply OK";

  private final UserAiModelConfigRepository configRepository;
  private final LlmGlobalSettingRepository globalSettingRepository;
  private final ApiKeyEncryptionService encryptionService;
  private final UserVendorCatalog vendorCatalog;
  private final ChatCompletionProbe probe;

  /**
   * Spring 只认这个构造器：探针固定用真实 HTTP 实现，容器里没有探针 Bean，
   * 不能把探针做成注入参数，否则启动时找不到 Bean 直接失败。
   */
  @Autowired
  public UserByokModelService(
      UserAiModelConfigRepository configRepository,
      LlmGlobalSettingRepository globalSettingRepository,
      ApiKeyEncryptionService encryptionService,
      UserVendorCatalog vendorCatalog) {
    this(configRepository, globalSettingRepository, encryptionService, vendorCatalog,
        HttpChatCompletionProbe.INSTANCE);
  }

  /** 包级构造器：单测注入探针，校验测试请求体而不真的发出网络请求。 */
  UserByokModelService(
      UserAiModelConfigRepository configRepository,
      LlmGlobalSettingRepository globalSettingRepository,
      ApiKeyEncryptionService encryptionService,
      UserVendorCatalog vendorCatalog,
      ChatCompletionProbe probe) {
    this.configRepository = configRepository;
    this.globalSettingRepository = globalSettingRepository;
    this.encryptionService = encryptionService;
    this.vendorCatalog = vendorCatalog;
    this.probe = probe;
  }

  /** 发一次最小 chat/completions 请求；抛异常表示连通性测试失败。 */
  interface ChatCompletionProbe {
    String send(String targetUrl, String plainApiKey, Map<String, Object> requestBody)
        throws Exception;
  }

  @Transactional(readOnly = true)
  public UserByokModelsResponse getMyModels(Long userId) {
    Map<String, UserAiModelConfigEntity> byModality = new LinkedHashMap<>();
    for (UserAiModelConfigEntity config : configRepository.findAllByUserId(userId)) {
      byModality.put(config.getModality(), config);
    }
    return new UserByokModelsResponse(
        resolveAllowPlatformFallback(),
        listVendorPresets(),
        toSlotDTO(UserAiModelConfigEntity.TEXT, byModality.get(UserAiModelConfigEntity.TEXT)),
        toSlotDTO(UserAiModelConfigEntity.VISION, byModality.get(UserAiModelConfigEntity.VISION)));
  }

  @Transactional
  public UserModelSlotDTO upsertMyModel(
      Long userId, String modality, UpsertUserModelRequest request) {
    String normalizedModality = normalizeModality(modality);
    VendorPreset vendor = requireVendorForModality(request.vendorCode(), normalizedModality);
    String modelName = requireModelName(request.modelName());

    KeyMaterial material = resolveKeyMaterial(
        userId, normalizedModality, vendor, request.apiKey(),
        Boolean.TRUE.equals(request.reuseTextKey()));

    UserAiModelConfigEntity entity = configRepository
        .findByUserIdAndModality(userId, normalizedModality)
        .orElseGet(() -> UserAiModelConfigEntity.builder()
            .userId(userId)
            .modality(normalizedModality)
            .build());
    entity.setVendorCode(vendor.code());
    entity.setModelName(modelName);
    entity.setEnabled(request.enabled() == null || request.enabled());
    applyKeyMaterial(entity, material);
    configRepository.save(entity);
    log.info("Saved user self-configured model: userId={}, modality={}, vendor={}, model={}",
        userId, normalizedModality, vendor.code(), modelName);
    return toSlotDTO(normalizedModality, entity);
  }

  @Transactional
  public void deleteMyModel(Long userId, String modality) {
    configRepository.deleteByUserIdAndModality(userId, normalizeModality(modality));
    log.info("Deleted user self-configured model: userId={}, modality={}", userId, modality);
  }

  /**
   * 连通性测试。故意不加 {@code @Transactional}：发外部 HTTP 不能占用数据库事务。
   */
  public ProviderTestResult testMyModel(Long userId, String modality, TestUserModelRequest request) {
    String normalizedModality = normalizeModality(modality);
    ResolvedTestTarget target = resolveTestTarget(userId, normalizedModality, request);
    String targetUrl =
        ApiPathResolver.resolveVersionedBaseUrl(target.vendor().baseUrl()) + "/chat/completions";
    Map<String, Object> requestBody = buildTestRequestBody(normalizedModality, target.modelName());
    target.vendor().applyRequestParams(requestBody, target.modelName());

    try {
      probe.send(targetUrl, target.plainApiKey(), requestBody);
      log.info("User self-configured model test succeeded: userId={}, modality={}, vendor={}, model={}",
          userId, normalizedModality, target.vendor().code(), target.modelName());
      return testResult(true, "连接成功", target.modelName());
    } catch (Exception e) {
      // 报错信息与日志都必须脱敏，避免厂商回显或异常消息把明文 Key 带出去
      String detail = sanitizeFailure(e.getMessage(), target.plainApiKey());
      log.warn("User self-configured model test failed: userId={}, modality={}, vendor={}, model={}, error={}",
          userId, normalizedModality, target.vendor().code(), target.modelName(), detail);
      return testResult(false, "连接失败：" + detail, target.modelName());
    }
  }

  private ProviderTestResult testResult(boolean success, String message, String modelName) {
    return ProviderTestResult.builder()
        .success(success)
        .message(message)
        .model(modelName)
        .build();
  }

  // ===== 平台兜底总开关 =====

  private boolean resolveAllowPlatformFallback() {
    return globalSettingRepository.findById(LlmGlobalSettingEntity.SINGLETON_ID)
        .map(LlmGlobalSettingEntity::isAllowPlatformFallback)
        .orElse(true);
  }

  // ===== 请求体构造 =====

  Map<String, Object> buildTestRequestBody(String modality, String modelName) {
    // 识图刻意不设置 detail: "auto"，部分厂商（如 MiniMax）不接受该字段
    Object content = UserAiModelConfigEntity.VISION.equals(modality)
        ? List.of(
            Map.of("type", "text", "text", VISION_TEST_PROMPT),
            Map.of("type", "image_url",
                "image_url", Map.of("url", "data:image/png;base64," + TEST_IMAGE_BASE64)))
        : TEXT_TEST_PROMPT;
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("model", modelName);
    body.put("messages", List.of(Map.of("role", "user", "content", content)));
    body.put("max_tokens", TEST_MAX_TOKENS);
    return body;
  }

  // ===== 校验与解析 =====

  String normalizeModality(String modality) {
    if (modality == null || modality.isBlank()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "模态不能为空，仅支持 TEXT / VISION");
    }
    String normalized = modality.trim().toUpperCase(Locale.ROOT);
    if (!UserAiModelConfigEntity.TEXT.equals(normalized)
        && !UserAiModelConfigEntity.VISION.equals(normalized)) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "模态仅支持 TEXT / VISION");
    }
    return normalized;
  }

  private VendorPreset requireVendorForModality(String vendorCode, String modality) {
    VendorPreset vendor = vendorCatalog.requireVendor(vendorCode);
    boolean supported = UserAiModelConfigEntity.VISION.equals(modality)
        ? vendor.supportsVision()
        : vendor.supportsText();
    if (!supported) {
      throw new BusinessException(ErrorCode.BAD_REQUEST,
          "厂商 '" + vendor.code() + "' 不支持该模态");
    }
    return vendor;
  }

  private String requireModelName(String modelName) {
    String normalized = trimOrNull(modelName);
    if (normalized == null) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "模型名不能为空");
    }
    if (normalized.length() > MAX_MODEL_NAME_LENGTH) {
      throw new BusinessException(ErrorCode.BAD_REQUEST,
          "模型名长度不能超过 " + MAX_MODEL_NAME_LENGTH + " 个字符");
    }
    return normalized;
  }

  /**
   * 解析待保存 / 待测的 Key 材料。
   *
   * <p>优先级：复用文字 Key（同厂商）&gt; 本次新填 Key &gt; 同厂商沿用旧密文；
   * 三条都不满足（首次创建且没填 Key、或换厂商没填 Key）直接拒绝。
   */
  private KeyMaterial resolveKeyMaterial(
      Long userId, String modality, VendorPreset vendor, String providedApiKey, boolean reuseTextKey) {
    String plainApiKey = trimOrNull(providedApiKey);

    if (UserAiModelConfigEntity.VISION.equals(modality) && reuseTextKey) {
      UserAiModelConfigEntity textConfig = configRepository
          .findByUserIdAndModality(userId, UserAiModelConfigEntity.TEXT)
          .orElseThrow(() -> new BusinessException(ErrorCode.BAD_REQUEST,
              "请先保存文字模型配置后再复用其 API Key"));
      if (!vendor.code().equals(textConfig.getVendorCode())) {
        throw new BusinessException(ErrorCode.BAD_REQUEST,
            "复用文字模型 Key 时，识图厂商必须与文字模型一致");
      }
      String textPlainKey = encryptionService.decrypt(
          textConfig.getApiKeyNonce(), textConfig.getApiKeyCiphertext());
      // 重新加密生成新 nonce：同一个 Key 在两行里用同一 nonce 会让 GCM nonce 复用
      return KeyMaterial.ofPlain(textPlainKey);
    }

    if (plainApiKey != null) {
      return KeyMaterial.ofPlain(plainApiKey);
    }

    UserAiModelConfigEntity existing = configRepository
        .findByUserIdAndModality(userId, modality)
        .orElse(null);
    if (existing != null) {
      if (!vendor.code().equals(existing.getVendorCode())) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "切换厂商时请重新填写 API Key");
      }
      return KeyMaterial.ofExisting(existing);
    }
    throw new BusinessException(ErrorCode.BAD_REQUEST, "请填写 API Key");
  }

  private void applyKeyMaterial(UserAiModelConfigEntity entity, KeyMaterial material) {
    if (material.hasPlainKey()) {
      ApiKeyEncryptionService.EncryptedValue encrypted =
          encryptionService.encrypt(material.plainApiKey());
      entity.setApiKeyNonce(encrypted.nonce());
      entity.setApiKeyCiphertext(encrypted.ciphertext());
      return;
    }
    entity.setApiKeyNonce(material.existingNonce());
    entity.setApiKeyCiphertext(material.existingCiphertext());
  }

  /**
   * 连通性测试必须拿到明文 Key：本次新填 / 复用文字 Key 直接用明文，
   * 同厂商沿用旧配置时解密已存密文，不能因为"没有新 Key"就拒绝测试。
   */
  private String decryptOrPlain(KeyMaterial material) {
    if (material.hasPlainKey()) {
      return material.plainApiKey();
    }
    return encryptionService.decrypt(material.existingNonce(), material.existingCiphertext());
  }

  private String decryptApiKey(UserAiModelConfigEntity config) {
    return encryptionService.decrypt(config.getApiKeyNonce(), config.getApiKeyCiphertext());
  }

  private ResolvedTestTarget resolveTestTarget(
      Long userId, String modality, TestUserModelRequest request) {
    // 只传 apiKey 或只勾 reuseTextKey 也算草稿，否则会被静默忽略而去测旧 Key
    String draftVendorCode = request == null ? null : trimOrNull(request.vendorCode());
    String draftModelName = request == null ? null : trimOrNull(request.modelName());
    String draftApiKey = request == null ? null : trimOrNull(request.apiKey());
    boolean reuseTextKey = request != null && Boolean.TRUE.equals(request.reuseTextKey());
    boolean draftProvided = draftVendorCode != null || draftModelName != null
        || draftApiKey != null || reuseTextKey;

    // 草稿允许留空厂商与模型名，两种情况都要先读已保存配置做回退
    Optional<UserAiModelConfigEntity> saved =
        configRepository.findByUserIdAndModality(userId, modality);
    if (!draftProvided) {
      UserAiModelConfigEntity stored = saved.orElseThrow(() ->
          new BusinessException(ErrorCode.BAD_REQUEST, "请先保存该模态的模型配置后再测试"));
      return new ResolvedTestTarget(
          vendorCatalog.requireVendor(stored.getVendorCode()),
          stored.getModelName(),
          decryptApiKey(stored));
    }

    VendorPreset vendor = requireVendorForModality(
        draftVendorCode != null ? draftVendorCode : requiredSavedVendorCode(saved), modality);
    String modelName = requireModelName(
        draftModelName != null ? draftModelName : requiredSavedModelName(saved));
    String plainApiKey = decryptOrPlain(resolveKeyMaterial(
        userId, modality, vendor, draftApiKey, reuseTextKey));
    return new ResolvedTestTarget(vendor, modelName, plainApiKey);
  }

  private String requiredSavedVendorCode(Optional<UserAiModelConfigEntity> saved) {
    return saved.map(UserAiModelConfigEntity::getVendorCode).orElseGet(() -> {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "请填写厂商编码");
    });
  }

  private String requiredSavedModelName(Optional<UserAiModelConfigEntity> saved) {
    return saved.map(UserAiModelConfigEntity::getModelName).orElseGet(() -> {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "请填写模型名");
    });
  }

  // ===== DTO 组装 =====

  private List<VendorPresetDTO> listVendorPresets() {
    return vendorCatalog.listVendors().stream()
        .map(vendor -> new VendorPresetDTO(
            vendor.code(), vendor.name(), vendor.baseUrl(),
            vendor.supportsText(), vendor.supportsVision(),
            vendor.textModels(), vendor.visionModels()))
        .toList();
  }

  /** 未配置的槽位一律回 configured=false，前端据此显示"未配置"。 */
  private UserModelSlotDTO toSlotDTO(String modality, UserAiModelConfigEntity config) {
    if (config == null) {
      return new UserModelSlotDTO(modality, null, null, null, null, false, false, null);
    }
    VendorPreset vendor = vendorCatalog.findVendor(config.getVendorCode()).orElse(null);
    return new UserModelSlotDTO(
        modality,
        config.getVendorCode(),
        vendor == null ? null : vendor.name(),
        config.getModelName(),
        maskApiKey(encryptionService.decrypt(config.getApiKeyNonce(), config.getApiKeyCiphertext())),
        true,
        config.isEnabled(),
        config.getUpdatedAt());
  }

  /** 脱敏：保留首尾各 3 位便于用户核对，长度不足直接全掩。 */
  String maskApiKey(String apiKey) {
    if (apiKey == null || apiKey.length() <= 6) {
      return "***";
    }
    return apiKey.substring(0, 3) + "***" + apiKey.substring(apiKey.length() - 3);
  }

  /**
   * 失败文案：先把明文 Key 换成掩码，再压缩长度，杜绝 Key 顺着报错信息外泄。
   */
  private String sanitizeFailure(String message, String plainApiKey) {
    if (message == null || message.isBlank()) {
      return "未知错误";
    }
    String normalized = message.replaceAll("\\s+", " ").trim();
    if (plainApiKey != null && !plainApiKey.isBlank()) {
      normalized = normalized.replace(plainApiKey, "***");
    }
    return normalized.length() <= MAX_ERROR_MESSAGE_LENGTH
        ? normalized
        : normalized.substring(0, MAX_ERROR_MESSAGE_LENGTH) + "...";
  }

  private String trimOrNull(String value) {
    if (value == null) {
      return null;
    }
    String normalized = value.trim();
    return normalized.isEmpty() ? null : normalized;
  }

  /** Key 材料：要么本次拿到明文，要么沿用已保存的密文（同厂商改模型名 / 开关）。 */
  private record KeyMaterial(
      String plainApiKey, String existingCiphertext, String existingNonce) {

    static KeyMaterial ofPlain(String plainApiKey) {
      return new KeyMaterial(plainApiKey, null, null);
    }

    static KeyMaterial ofExisting(UserAiModelConfigEntity existing) {
      return new KeyMaterial(
          null, existing.getApiKeyCiphertext(), existing.getApiKeyNonce());
    }

    boolean hasPlainKey() {
      return plainApiKey != null;
    }

  }

  private record ResolvedTestTarget(VendorPreset vendor, String modelName, String plainApiKey) {
  }

  /**
   * 真实 HTTP 探测实现。
   *
   * <p>地址过滤器只放行公网地址：loopback 与 198.18.0.0/15 一律拒绝，
   * 配合"baseUrl 只能取白名单"形成两道 SSRF 防线。
   */
  static class HttpChatCompletionProbe implements ChatCompletionProbe {

    static final HttpChatCompletionProbe INSTANCE = new HttpChatCompletionProbe();

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);

    @Override
    public String send(String targetUrl, String plainApiKey, Map<String, Object> requestBody) {
      HttpClientSettings settings = HttpClientSettings.defaults()
          .withConnectTimeout(CONNECT_TIMEOUT)
          .withReadTimeout(READ_TIMEOUT)
          .withInetAddressFilter(InetAddressFilter.externalAddresses());
      RestClient restClient = RestClient.builder()
          .defaultHeader("Authorization", "Bearer " + plainApiKey)
          .requestFactory(ClientHttpRequestFactoryBuilder.jdk().build(settings))
          .build();
      return restClient.post()
          .uri(URI.create(targetUrl))
          .body(requestBody)
          .retrieve()
          .toEntity(String.class)
          .getBody();
    }
  }

}
