package interview.guide.modules.practice.port;

import java.util.Optional;

public interface PaperAssetPort {
  record Asset(String key, String kind, String role, byte[] bytes) {}

  Optional<Asset> find(Long paperId, String assetId);

  /**
   * 读取任意状态的素材，仅供已校验会话归属和 paper_json 引用的历史只读路径使用。
   */
  Optional<Asset> findForRead(Long paperId, String assetId);

  Optional<String> findPageImageKey(Long paperId, int pageNo);
}
