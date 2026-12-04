package interview.guide.modules.resume.repository;

import interview.guide.modules.resume.model.PaperAssetEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface PaperAssetRepository extends JpaRepository<PaperAssetEntity, Long> {

  List<PaperAssetEntity> findByPaperIdOrderByIdAsc(Long paperId);

  Optional<PaperAssetEntity> findByPaperIdAndAssetKey(Long paperId, String assetKey);

  List<PaperAssetEntity> findByPaperIdAndStatusOrderByIdAsc(Long paperId, String status);

  Optional<PaperAssetEntity> findByPaperIdAndAssetKeyAndStatus(Long paperId, String assetKey, String status);

  List<PaperAssetEntity> findByPaperIdAndParentKeyAndKindOrderByIdAsc(
      Long paperId, String parentKey, String kind);

  List<PaperAssetEntity> findByPaperIdAndSourceAttemptIdOrderByIdAsc(
      Long paperId, String sourceAttemptId);

  @Modifying
  @Query("UPDATE PaperAssetEntity asset SET asset.status = 'ORPHANED', "
      + "asset.orphanReason = 'SUPERSEDED' WHERE asset.paperId = :paperId "
      + "AND asset.parentKey = :parentKey AND asset.kind = 'OPTION_ITEM' "
      + "AND asset.status = 'ACTIVE'")
  int supersedeActiveTiles(@Param("paperId") Long paperId, @Param("parentKey") String parentKey);

  @Transactional
  @Modifying
  void deleteByPaperId(Long paperId);
}
