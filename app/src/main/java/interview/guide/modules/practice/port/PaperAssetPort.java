package interview.guide.modules.practice.port;

import java.util.Optional;

public interface PaperAssetPort {
  record Asset(String key, String kind, String role, byte[] bytes) {}

  Optional<Asset> find(Long paperId, String assetId);

  Optional<String> findPageImageKey(Long paperId, int pageNo);
}
