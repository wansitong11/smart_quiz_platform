package interview.guide.modules.voiceinterview.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "voice_evaluation_versions", uniqueConstraints =
    @UniqueConstraint(columnNames = {"session_id", "attempt_id"}))
@Getter
@Setter
public class VoiceEvaluationVersionEntity {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "session_id", nullable = false)
  private Long sessionId;

  @Column(name = "attempt_id", nullable = false, length = 36)
  private String attemptId;

  @Column(name = "result_json", nullable = false, columnDefinition = "TEXT")
  private String resultJson;
}
