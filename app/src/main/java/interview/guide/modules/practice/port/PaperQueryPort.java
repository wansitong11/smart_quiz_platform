package interview.guide.modules.practice.port;

import interview.guide.modules.practice.model.PracticePaperEntity;
import java.util.Optional;

public interface PaperQueryPort {
  Optional<PracticePaperEntity> findById(Long id);
}
