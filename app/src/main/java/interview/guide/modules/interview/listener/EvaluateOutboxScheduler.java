package interview.guide.modules.interview.listener;

import interview.guide.modules.interview.config.InterviewEvaluationRecoveryProperties;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class EvaluateOutboxScheduler {
  private final JdbcTemplate jdbc;
  private final EvaluateStreamProducer producer;
  private final InterviewEvaluationRecoveryProperties properties;

  private record PendingTask(String sessionId, String taskId) {}

  @Scheduled(fixedDelayString = "${app.async.recovery.interview-evaluate.interval-ms:60000}")
  public void dispatchPending() {
    if (!properties.isEnabled()) {
      return;
    }
    LocalDateTime threshold = LocalDateTime.now().minusMinutes(15);
    List<PendingTask> tasks = jdbc.query("SELECT o.session_id, o.evaluate_task_id "
            + "FROM interview_evaluation_outbox o JOIN practice_sessions s ON s.session_id = o.session_id "
            + "AND s.evaluate_task_id = o.evaluate_task_id WHERE s.evaluate_status = 'PENDING' "
            + "AND (o.delivered_at IS NULL OR o.delivered_at < ?) ORDER BY o.created_at LIMIT 100",
        (row, number) -> new PendingTask(row.getString(1), row.getString(2)), threshold);
    for (PendingTask task : tasks) {
      if (producer.sendPendingTask(task.sessionId())) {
        jdbc.update("UPDATE interview_evaluation_outbox SET delivered_at = ? "
            + "WHERE session_id = ? AND evaluate_task_id = ?", LocalDateTime.now(),
            task.sessionId(), task.taskId());
      }
    }
  }
}
