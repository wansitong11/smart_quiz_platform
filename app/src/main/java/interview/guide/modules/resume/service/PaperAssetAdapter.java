package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.practice.port.PaperAssetPort;
import interview.guide.modules.resume.model.PaperAssetEntity;
import interview.guide.modules.resume.model.PaperPageEntity;
import interview.guide.modules.resume.repository.PaperPageRepository;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class PaperAssetAdapter implements PaperAssetPort {
  private final PaperAssetService assetService;
  private final PaperPageRepository pageRepository;
  private final PageImageNormalizer imageNormalizer;

  @Override
  public Optional<Asset> find(Long paperId, String assetId) {
    return assetService.find(paperId, assetId).map(this::toAsset);
  }

  @Override
  public Optional<Asset> findForRead(Long paperId, String assetId) {
    return assetService.findAny(paperId, assetId).map(this::toRawAsset);
  }

  @Override
  public Optional<Asset> findForGrading(Long paperId, String assetId) {
    return assetService.findAny(paperId, assetId).map(this::toAsset);
  }

  private Asset toAsset(PaperAssetEntity asset) {
    if (asset.getStorageKey() == null) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "题目图片不可用");
    }
    byte[] bytes = assetService.download(asset);
    try {
      bytes = imageNormalizer.prepareForVision(bytes);
    } catch (Exception exception) {
      log.warn("图形批改图片预处理失败，使用原图: asset={}, error={}",
          asset.getAssetKey(), exception.getMessage());
    }
    return new Asset(asset.getAssetKey(), asset.getKind(), asset.getRole(), bytes);
  }

  private Asset toRawAsset(PaperAssetEntity asset) {
    if (asset.getStorageKey() == null) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "题目图片不可用");
    }
    return new Asset(asset.getAssetKey(), asset.getKind(), asset.getRole(),
        assetService.download(asset));
  }

  @Override
  public Optional<String> findPageImageKey(Long paperId, int pageNo) {
    return pageRepository.findByPaperIdAndPageNo(paperId, pageNo)
        .map(PaperPageEntity::getImageKey);
  }
}
