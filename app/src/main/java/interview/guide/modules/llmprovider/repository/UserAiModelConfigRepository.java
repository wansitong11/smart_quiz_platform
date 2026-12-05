package interview.guide.modules.llmprovider.repository;

import interview.guide.modules.llmprovider.model.UserAiModelConfigEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserAiModelConfigRepository
    extends JpaRepository<UserAiModelConfigEntity, Long> {

  List<UserAiModelConfigEntity> findAllByUserId(Long userId);

  Optional<UserAiModelConfigEntity> findByUserIdAndModality(Long userId, String modality);

  void deleteByUserIdAndModality(Long userId, String modality);
}
