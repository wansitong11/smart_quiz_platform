package interview.guide.modules.resume.listener;

import interview.guide.common.async.AbstractStreamProducer;
import interview.guide.common.constant.AsyncTaskStreamConstants;
import interview.guide.infrastructure.redis.RedisService;
import interview.guide.modules.resume.log.PaperFlowLog;
import interview.guide.modules.resume.repository.ResumeRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.LinkedHashMap;

/**
 * 试卷图片识别任务生产者：把「逐页识别」投递到 Redis Stream。
 */
@Slf4j
@Component
public class PaperRecognitionStreamProducer
    extends AbstractStreamProducer<PaperRecognitionStreamProducer.RecognitionTaskPayload> {

  private final ResumeRepository resumeRepository;

  static final String RECOGNITION_TASK_ID = "recognitionTaskId";

  record RecognitionTaskPayload(Long paperId, String inputTaskId, String recognitionTaskId, boolean route) {
  }

  public PaperRecognitionStreamProducer(RedisService redisService, ResumeRepository resumeRepository) {
    super(redisService);
    this.resumeRepository = resumeRepository;
  }

  public boolean sendRecognitionTask(Long paperId) {
    return sendRecognitionTask(paperId, null);
  }

  public boolean sendRecognitionTask(Long paperId, String expectedTaskId) {
    PaperFlowLog.event("PAPER_RECOGNITION_PRODUCER_REQUEST paperId={}", paperId);
    var paper = resumeRepository.findById(paperId).orElse(null);
    if (paper == null || paper.getRecognitionTaskId() == null
        || (expectedTaskId != null && !expectedTaskId.equals(paper.getRecognitionTaskId()))
        || paper.getRecognitionTaskOwnerId() == null
        || !paper.getRecognitionTaskOwnerId().equals(paper.getOwnerId())) {
      return false;
    }
    boolean sent = sendTask(new RecognitionTaskPayload(paperId, paper.getInputTaskId(),
        paper.getRecognitionTaskId(), false));
    PaperFlowLog.event("PAPER_RECOGNITION_PRODUCER_RESULT paperId={}, sent={}", paperId, sent);
    return sent;
  }

  public boolean sendInputRoute(Long paperId, String inputTaskId) {
    var paper = resumeRepository.findById(paperId).orElse(null);
    if (paper == null || !inputTaskId.equals(paper.getInputTaskId())
        || paper.getRecognitionTaskId() == null || paper.getRecognitionTaskOwnerId() == null
        || !paper.getRecognitionTaskOwnerId().equals(paper.getOwnerId())) {
      return false;
    }
    return sendTask(new RecognitionTaskPayload(paperId, inputTaskId, paper.getRecognitionTaskId(), true));
  }

  @Override
  protected String taskDisplayName() {
    return "试卷识别";
  }

  @Override
  protected String streamKey() {
    return AsyncTaskStreamConstants.PAPER_RECOGNITION_STREAM_KEY;
  }

  @Override
  protected Map<String, String> buildMessage(RecognitionTaskPayload payload) {
    Map<String, String> message = new LinkedHashMap<>();
    message.put(AsyncTaskStreamConstants.FIELD_PAPER_ID, payload.paperId().toString());
    message.put(AsyncTaskStreamConstants.FIELD_RETRY_COUNT, "0");
    message.put(RECOGNITION_TASK_ID, payload.recognitionTaskId());
    if (payload.inputTaskId() != null) {
      message.put(AsyncTaskStreamConstants.FIELD_TASK_ID, payload.inputTaskId());
    }
    return message;
  }

  @Override
  protected String payloadIdentifier(RecognitionTaskPayload payload) {
    return "paperId=" + payload.paperId();
  }

  @Override
  protected void onSendFailed(RecognitionTaskPayload payload, String error) {
    if (payload.route()) {
      return;
    }
    resumeRepository.failRecognitionTaskIfPending(
        payload.paperId(), payload.recognitionTaskId(), truncateError(error), LocalDateTime.now());
  }

  @Override
  protected void logSendFailure(RecognitionTaskPayload payload, Exception error) {
    PaperFlowLog.error("PAPER_RECOGNITION_PRODUCER_FAILED paperId={}", error, payload.paperId());
  }
}
