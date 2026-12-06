package interview.guide.modules.resume.listener;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.common.ai.AiFeature;
import interview.guide.common.async.recovery.PaperInputRecoveryProperties;
import interview.guide.modules.resume.repository.ResumeRepository;
import interview.guide.modules.resume.service.PaperOriginalUploadService;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class PaperOriginalUploadRecoveryScheduler {
  private final ResumeRepository papers;
  private final PaperOriginalUploadService uploads;
  private final PaperInputStreamProducer producer;
  private final PaperInputRecoveryProperties properties;

  @Scheduled(fixedDelayString = "${app.async.recovery.paper-input.interval-ms:60000}")
  public void recover() {
    if (!properties.isEnabled()) {
      return;
    }
    var threshold = LocalDateTime.now().minus(properties.getProcessingThreshold());
    for (var paper : papers.findStaleOriginalUploads(threshold, PageRequest.of(0, properties.getBatchSize()))) {
      try {
        if (uploads.recoverUploaded(paper.getId(), paper.getInputTaskId(), paper.getInputUploadAttemptId())) {
          AiCallContextHolder.runWith(
              AiCallContextHolder.recoveryContext(paper.getOwnerId(), AiFeature.PAPER_IMPORT),
              () -> producer.sendInputTask(paper.getId(), paper.getInputTaskId()));
        }
      } catch (RuntimeException error) {
        log.warn("原文件恢复失败，保留候选等待重试: paperId={}", paper.getId(), error);
      }
    }
  }
}
