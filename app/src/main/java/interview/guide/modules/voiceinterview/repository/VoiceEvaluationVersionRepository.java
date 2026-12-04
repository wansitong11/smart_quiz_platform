package interview.guide.modules.voiceinterview.repository;

import interview.guide.modules.voiceinterview.model.VoiceEvaluationVersionEntity;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface VoiceEvaluationVersionRepository extends JpaRepository<VoiceEvaluationVersionEntity, Long> {
  Optional<VoiceEvaluationVersionEntity> findBySessionIdAndAttemptId(Long sessionId, String attemptId);
}
