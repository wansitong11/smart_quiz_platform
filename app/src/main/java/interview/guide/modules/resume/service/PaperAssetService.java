package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.modules.resume.document.DocAsset;
import interview.guide.modules.resume.model.PaperAssetEntity;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import interview.guide.modules.resume.log.PaperFlowLog;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 页面资源的存取：图片落 S3，元数据落 paper_assets。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaperAssetService {

  private final PaperAssetRepository assetRepository;
  private final FileStorageService storageService;
  private final PaperInputObjectService inputObjects;
  private final PaperRecognitionObjectService recognitionObjects;
  private final PaperOptionTileWriteService optionTiles;

  public PageAssetWriteResult prepareRecognitionGeneration(
      Long paperId, int pageNo, List<DocAsset> assets, String taskId, String attemptId,
      Long ownerId, String pageAttemptId) {
    List<PaperAssetEntity> prepared = new ArrayList<>();
    Map<String, String> keyMapping = new LinkedHashMap<>();
    for (DocAsset asset : assets) {
      if (asset.bytes() == null || asset.bytes().length == 0) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "识别素材内容为空");
      }
      byte[] snapshot = asset.bytes().clone();
      String versionedKey = PaperAssetKey.versioned(asset.key(), pageAttemptId);
      String storageKey = recognitionObjects.uploadAsset(paperId, pageNo, taskId, attemptId,
          ownerId, pageAttemptId, paperId + "-" + versionedKey + ".jpg", snapshot);
      PaperAssetEntity entity = new PaperAssetEntity();
      entity.setPaperId(paperId);
      entity.setPageNo(pageNo);
      entity.setAssetKey(versionedKey);
      entity.setSourceAttemptId(pageAttemptId);
      entity.setKind(asset.kind().name());
      entity.setRole(asset.role() == null ? null : asset.role().name());
      entity.setStorageKey(storageKey);
      entity.setContentSha256(storageService.sha256Hex(snapshot));
      entity.setContentLength((long) snapshot.length);
      entity.setAnchorLine(asset.anchorLineIndex());
      entity.setAnchorText(asset.anchorText());
      entity.setLayout(asset.layout());
      entity.setOptionCount(asset.optionCount());
      entity.setWidth(asset.width());
      entity.setHeight(asset.height());
      if (asset.rect() != null) {
        entity.setRectJson(String.format("[%s,%s,%s,%s]",
            asset.rect()[0], asset.rect()[1], asset.rect()[2], asset.rect()[3]));
      }
      prepared.add(entity);
      keyMapping.put(asset.key(), versionedKey);
    }
    return new PageAssetWriteResult(Map.copyOf(keyMapping), List.copyOf(prepared));
  }

  public PageAssetWriteResult prepareInputGeneration(
      Long paperId, int pageNo, List<DocAsset> assets, String taskId, String attemptId) {
    List<PaperAssetEntity> prepared = new ArrayList<>();
    Map<String, String> keyMapping = new LinkedHashMap<>();
    for (DocAsset asset : assets) {
      if (asset.bytes() == null || asset.bytes().length == 0) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "输入素材内容为空");
      }
      byte[] snapshot = asset.bytes().clone();
      String versionedKey = PaperAssetKey.versioned(asset.key(), attemptId);
      String storageKey = inputObjects.uploadAsset(paperId, paperId + "-" + versionedKey + ".jpg",
          taskId, attemptId, snapshot);
      PaperAssetEntity entity = new PaperAssetEntity();
      entity.setPaperId(paperId);
      entity.setPageNo(pageNo);
      entity.setAssetKey(versionedKey);
      entity.setSourceAttemptId(attemptId);
      entity.setKind(asset.kind().name());
      entity.setRole(asset.role() == null ? null : asset.role().name());
      entity.setStorageKey(storageKey);
      entity.setContentSha256(storageService.sha256Hex(snapshot));
      entity.setContentLength((long) snapshot.length);
      entity.setAnchorLine(asset.anchorLineIndex());
      entity.setAnchorText(asset.anchorText());
      entity.setLayout(asset.layout());
      entity.setOptionCount(asset.optionCount());
      entity.setWidth(asset.width());
      entity.setHeight(asset.height());
      if (asset.rect() != null) {
        entity.setRectJson(String.format("[%s,%s,%s,%s]",
            asset.rect()[0], asset.rect()[1], asset.rect()[2], asset.rect()[3]));
      }
      prepared.add(entity);
      keyMapping.put(asset.key(), versionedKey);
    }
    return new PageAssetWriteResult(Map.copyOf(keyMapping), List.copyOf(prepared));
  }

  public PaperAssetEntity saveTile(Long paperId, int pageNo, String key, String parentKey,
                                   byte[] bytes, int width, int height,
                                   String sourceAttemptId) {
    return optionTiles.save(paperId, pageNo, key, parentKey, bytes, width, height, sourceAttemptId);
  }

  public void deleteOptionTiles(Long paperId, String versionedParentKey) {
    optionTiles.supersedeExcept(paperId, versionedParentKey, List.of());
  }

  public void supersedeOptionTilesExcept(Long paperId, String versionedParentKey,
                                        List<String> retainedKeys) {
    optionTiles.supersedeExcept(paperId, versionedParentKey, retainedKeys);
  }

  @Transactional
  public void deleteBySourceAttemptId(Long paperId, String sourceAttemptId) {
    List<PaperAssetEntity> assets =
        assetRepository.findByPaperIdAndSourceAttemptIdOrderByIdAsc(paperId, sourceAttemptId);
    if (assets.isEmpty()) {
      return;
    }
    PaperFlowLog.warn("ASSET_ATTEMPT_REPORT_ONLY paperId={}, attempt={}, count={}",
        paperId, sourceAttemptId, assets.size());
  }

  public void updateCutOffsets(PaperAssetEntity asset, String cutOffsets) {
    optionTiles.updateCutOffsets(asset.getPaperId(), asset.getAssetKey(),
        asset.getSourceAttemptId(), cutOffsets);
  }

  public List<PaperAssetEntity> list(Long paperId) {
    return assetRepository.findByPaperIdAndStatusOrderByIdAsc(paperId, "ACTIVE");
  }

  public Optional<PaperAssetEntity> find(Long paperId, String assetKey) {
    return assetRepository.findByPaperIdAndAssetKeyAndStatus(paperId, assetKey, "ACTIVE");
  }

  /**
   * 任意状态读取，仅供已校验会话归属和引用的历史只读路径使用。
   */
  public Optional<PaperAssetEntity> findAny(Long paperId, String assetKey) {
    return assetRepository.findByPaperIdAndAssetKey(paperId, assetKey);
  }

  public byte[] download(PaperAssetEntity asset) {
    if (asset.getStorageKey() == null) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "该资源没有图片");
    }
    return storageService.downloadFile(asset.getStorageKey());
  }

  public void deleteByPaperId(Long paperId) {
    for (PaperAssetEntity asset : assetRepository.findByPaperIdOrderByIdAsc(paperId)) {
      try {
        storageService.deleteIfExists(asset.getStorageKey());
      } catch (Exception e) {
        log.warn("删除资源失败: key={}, error={}", asset.getStorageKey(), e.getMessage());
        PaperFlowLog.error("ASSET_DELETE_FAILED key={}", e, asset.getStorageKey());
      }
    }
    assetRepository.deleteByPaperId(paperId);
  }

  public record PageAssetWriteResult(
      Map<String, String> originalKeyToVersionedKey,
      List<PaperAssetEntity> entities
  ) {
  }
}
