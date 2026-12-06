package interview.guide.modules.llmprovider.service;

import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.model.UserAiModelConfigEntity;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.UserAiModelConfigRepository;
import interview.guide.modules.llmprovider.service.UserVendorCatalog.VendorPreset;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 用户自配模型状态的轻量查询叶子服务。
 *
 * <p>只依赖仓库与厂商白名单，不依赖 ChatClientFactory / LlmProviderRegistry / AiCallRecorder，
 * 供计费预算与额度视图使用，避免 Spring 循环依赖。</p>
 */
@Service
@RequiredArgsConstructor
public class UserByokStatusResolver {

  private final UserAiModelConfigRepository configRepository;
  private final UserVendorCatalog vendorCatalog;
  private final LlmGlobalSettingRepository globalSettingRepository;

  /** 用户在该模态存在已启用配置，且厂商在白名单内并支持该模态。 */
  public boolean isUserUsingByok(Long userId, String modality) {
    if (userId == null
        || (!UserAiModelConfigEntity.TEXT.equals(modality)
            && !UserAiModelConfigEntity.VISION.equals(modality))) {
      return false;
    }
    boolean vision = UserAiModelConfigEntity.VISION.equals(modality);
    return configRepository.findByUserIdAndModality(userId, modality)
        .filter(UserAiModelConfigEntity::isEnabled)
        .flatMap(config -> vendorCatalog.findVendor(config.getVendorCode()))
        .filter((VendorPreset vendor) -> vision ? vendor.supportsVision() : vendor.supportsText())
        .isPresent();
  }

  /** 全局是否允许免费用户回退平台模型；设置缺失时默认允许。 */
  public boolean isAllowPlatformFallback() {
    return globalSettingRepository.findById(LlmGlobalSettingEntity.SINGLETON_ID)
        .map(LlmGlobalSettingEntity::isAllowPlatformFallback)
        .orElse(true);
  }
}
