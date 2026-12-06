package interview.guide.modules.resume.listener;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.common.ai.AiFeature;
import interview.guide.common.async.recovery.PaperRecognitionRecoveryProperties;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.resume.log.PaperFlowLog;
import interview.guide.modules.resume.repository.ResumeRepository;
import interview.guide.modules.resume.service.PaperPageRecognitionProcessor;
import interview.guide.modules.resume.service.PaperRecognitionPagePublishService;
import interview.guide.modules.resume.service.RecognitionExecution;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 试卷识别卡住任务恢复调度器：语义与切题恢复一致，只是换了状态字段。
 */
@Slf4j
@Component
public class PaperRecognitionRecoveryScheduler {

  private final ResumeRepository resumeRepository;
  private final PaperRecognitionStreamProducer producer;
  private final PaperRecognitionRecoveryProperties properties;
  private final PaperPageRecognitionProcessor pageRecognitionProcessor;
  private final PaperRecognitionPagePublishService pagePublisher;

  public PaperRecognitionRecoveryScheduler(ResumeRepository resumeRepository,
                                           PaperRecognitionStreamProducer producer,
                                           PaperRecognitionRecoveryProperties properties,
                                           PaperPageRecognitionProcessor pageRecognitionProcessor,
                                           PaperRecognitionPagePublishService pagePublisher) {
    this.resumeRepository = resumeRepository;
    this.producer = producer;
    this.properties = properties;
    this.pageRecognitionProcessor = pageRecognitionProcessor;
    this.pagePublisher = pagePublisher;
  }

  @Scheduled(fixedDelayString = "${app.async.recovery.paper-recognition.interval-ms:60000}",
      initialDelayString = "${app.async.recovery.paper-recognition.interval-ms:60000}")
  public void recoverStuckTasks() {
    if (!properties.isEnabled()) {
      return;
    }
    LocalDateTime now = LocalDateTime.now();
    List<PracticePaperEntity> stalePending = resumeRepository.findStaleByRecognitionStatus(
        RecognitionStatus.PENDING, now.minus(properties.getPendingThreshold()),
        PageRequest.of(0, properties.getBatchSize()));
    PaperFlowLog.event("PAPER_RECOVERY_SCAN pending={}, pendingThreshold={}, batchSize={}",
        stalePending.size(), properties.getPendingThreshold(), properties.getBatchSize());
    for (PracticePaperEntity paper : stalePending) {
      if (!hasTaskIdentity(paper)) {
        log.warn("历史识别任务缺少有效归属，需要人工核对: paperId={}", paper.getId());
        continue;
      }
      recover(paper, true);
    }
    List<PracticePaperEntity> staleProcessing = resumeRepository.findStaleByRecognitionStatus(
        RecognitionStatus.PROCESSING, now.minus(properties.getProcessingThreshold()),
        PageRequest.of(0, properties.getBatchSize()));
    PaperFlowLog.event("PAPER_RECOVERY_SCAN processing={}, processingThreshold={}, "
            + "batchSize={}",
        staleProcessing.size(), properties.getProcessingThreshold(), properties.getBatchSize());
    for (PracticePaperEntity paper : staleProcessing) {
      if (!hasTaskIdentity(paper)) {
        log.warn("历史识别任务缺少有效归属，需要人工核对: paperId={}", paper.getId());
        continue;
      }
      RecognitionExecution execution = new RecognitionExecution(paper.getRecognitionTaskId(),
          paper.getRecognitionAttemptId(), paper.getRecognitionTaskOwnerId());
      if (pagePublisher.recoverStale(paper.getId(), execution,
          now.minus(properties.getProcessingThreshold()))) {
        recover(paper, false);
      }
    }
  }

  private boolean hasTaskIdentity(PracticePaperEntity paper) {
    return paper.getRecognitionTaskId() != null && !paper.getRecognitionTaskId().isBlank()
        && paper.getRecognitionTaskOwnerId() != null
        && paper.getRecognitionTaskOwnerId().equals(paper.getOwnerId());
  }

  private void recover(PracticePaperEntity paper, boolean alreadyPending) {
    Long paperId = paper.getId();
    PaperFlowLog.event("PAPER_RECOVERY_BEGIN paperId={}, alreadyPending={}",
        paperId, alreadyPending);
    LocalDateTime now = LocalDateTime.now();
    if (!pagePublisher.prepareRecovery(paperId, paper.getRecognitionTaskId(),
        paper.getRecognitionTaskOwnerId(), now.minus(properties.getPendingThreshold()),
        alreadyPending, properties.getMaxRecoveryCount())) {
      return;
    }
    boolean sent = AiCallContextHolder.supplyWith(
        AiCallContextHolder.recoveryContext(paper.getRecognitionTaskOwnerId(), AiFeature.PAPER_RECOGNIZE),
        () -> producer.sendRecognitionTask(paperId, paper.getRecognitionTaskId()));
    log.info("试卷识别卡住任务已补投: paperId={}, sent={}, recoveryCount={}",
        paperId, sent, paper.getRecognitionRecoveryCount());
    PaperFlowLog.event("PAPER_RECOVERY_END paperId={}, sent={}, recoveryCount={}",
        paperId, sent, paper.getRecognitionRecoveryCount());
  }
}
