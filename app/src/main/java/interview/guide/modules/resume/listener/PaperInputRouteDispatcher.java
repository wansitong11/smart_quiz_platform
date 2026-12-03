package interview.guide.modules.resume.listener;

import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class PaperInputRouteDispatcher {
  private final JdbcTemplate jdbc;
  private final ResumeRepository papers;
  private final PaperRecognitionStreamProducer recognition;
  private final PaperExtractionStreamProducer extraction;

  private record Route(String taskId, long paperId, String downstream) {}

  @Scheduled(fixedDelayString = "${app.async.recovery.paper-input.interval-ms:60000}")
  public void dispatchPending() {
    List<Route> routes = jdbc.query("SELECT input_task_id, paper_id, downstream_type "
        + "FROM paper_input_routes WHERE delivered_at IS NULL ORDER BY created_at LIMIT 100",
        (row, number) -> new Route(row.getString(1), row.getLong(2), row.getString(3)));
    for (Route route : routes) {
      var paper = papers.findById(route.paperId()).orElse(null);
      if (paper == null || !route.taskId().equals(paper.getInputTaskId())) {
        log.warn("输入路由归属不匹配，需要人工核对: paperId={}, taskId={}",
            route.paperId(), route.taskId());
        continue;
      }
      boolean sent;
      if ("EXTRACTION".equals(route.downstream())) {
        if (!route.taskId().equals(paper.getAnalysisTaskId())) {
          continue;
        }
        sent = paper.getAnalysisStatus() != AsyncTaskStatus.PENDING
            || extraction.sendInputRoute(route.paperId(), route.taskId());
      } else if ("RECOGNITION".equals(route.downstream())) {
        sent = paper.getRecognitionStatus() != RecognitionStatus.PENDING
            || recognition.sendInputRoute(route.paperId(), route.taskId());
      } else {
        log.warn("输入路由类型未知: paperId={}, type={}", route.paperId(), route.downstream());
        continue;
      }
      if (sent) {
        jdbc.update("UPDATE paper_input_routes SET delivered_at = ? "
            + "WHERE input_task_id = ? AND delivered_at IS NULL", LocalDateTime.now(), route.taskId());
      }
    }
  }
}
