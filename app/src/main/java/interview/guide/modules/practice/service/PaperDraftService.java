package interview.guide.modules.practice.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.practice.model.BatchSubmitAnswerRequest.AnswerItem;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.PaperDraftConflict;
import interview.guide.modules.practice.model.PaperDraftRequest;
import interview.guide.modules.practice.model.PaperDraftResponse;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticeAnswerEntity;
import interview.guide.modules.practice.repository.InterviewAnswerRepository;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class PaperDraftService {
  private final EvaluationSubmissionService guard;
  private final InterviewAnswerRepository answers;
  private final InterviewSessionRepository sessions;
  private final ObjectMapper objectMapper;

  public record DraftResult(PaperDraftResponse saved, PaperDraftConflict conflict) {}

  @Transactional(rollbackFor = Exception.class)
  public PaperDraftConflict read(String sessionId) {
    var session = guard.lockForDraftRead(sessionId);
    if (!"PAPER".equals(session.getSourceType())) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "该会话不是试卷作答");
    }
    return new PaperDraftConflict(session.getAnswersRevision(),
        toItems(answers.findBySession_SessionIdOrderByQuestionIndex(sessionId)));
  }

  @Transactional(rollbackFor = Exception.class)
  public DraftResult save(String sessionId, PaperDraftRequest request) {
    var session = guard.lockForSubmission(sessionId);
    if (!"PAPER".equals(session.getSourceType())) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "该会话不是试卷作答");
    }
    List<PracticeAnswerEntity> existing = answers.findBySession_SessionIdOrderByQuestionIndex(sessionId);
    if (request.expectedRevision() == null || request.expectedRevision() != session.getAnswersRevision()) {
      return new DraftResult(null, new PaperDraftConflict(session.getAnswersRevision(), toItems(existing)));
    }
    List<InterviewQuestionDTO> questions = PaperTree.parse(objectMapper, session.getPaperJson()).flattenQuestions();
    Map<Integer, PracticeAnswerEntity> byIndex = new HashMap<>();
    existing.forEach(answer -> byIndex.put(answer.getQuestionIndex(), answer));
    Set<Integer> seen = new HashSet<>();
    List<PracticeAnswerEntity> saves = new ArrayList<>();
    List<PracticeAnswerEntity> deletes = new ArrayList<>();
    for (AnswerItem item : request.answers()) {
      int index = item.questionIndex();
      if (index < 0 || index >= questions.size() || !seen.add(index)) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "答案题号无效或重复");
      }
      List<String> keys = item.selectedKeys() == null ? List.of() : item.selectedKeys().stream()
          .filter(key -> key != null && !key.isBlank()).map(String::trim).map(String::toUpperCase)
          .distinct().sorted().toList();
      String text = item.answer() == null ? "" : item.answer();
      PracticeAnswerEntity entity = byIndex.get(index);
      if (keys.isEmpty() && text.isBlank()) {
        if (entity != null) {
          deletes.add(entity);
        }
        continue;
      }
      InterviewQuestionDTO question = questions.get(index);
      if (entity == null) {
        entity = new PracticeAnswerEntity();
        entity.setSession(session);
        entity.setQuestionIndex(index);
      }
      entity.setQuestion(question.question());
      entity.setCategory(question.category());
      entity.setUserAnswer(question.isChoiceQuestion() && !keys.isEmpty() ? String.join("", keys) : text);
      entity.setAnswerJson(objectMapper.writeValueAsString(Map.of("selectedKeys", keys, "text", text)));
      entity.setAutoScored(question.isChoiceQuestion());
      saves.add(entity);
    }
    answers.deleteAll(deletes);
    answers.saveAll(saves);
    session.setAnswersRevision(session.getAnswersRevision() + 1);
    sessions.save(session);
    return new DraftResult(new PaperDraftResponse(sessionId, session.getAnswersRevision(),
        LocalDateTime.now(), saves.size()), null);
  }

  @Transactional(rollbackFor = Exception.class)
  public DraftResult clear(String sessionId, long expectedRevision) {
    var session = guard.lockForSubmission(sessionId);
    if (!"PAPER".equals(session.getSourceType())) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "该会话不是试卷作答");
    }
    List<PracticeAnswerEntity> existing = answers.findBySession_SessionIdOrderByQuestionIndex(sessionId);
    if (expectedRevision != session.getAnswersRevision()) {
      return new DraftResult(null, new PaperDraftConflict(session.getAnswersRevision(), toItems(existing)));
    }
    answers.deleteAll(existing);
    session.setAnswersRevision(session.getAnswersRevision() + 1);
    sessions.save(session);
    return new DraftResult(new PaperDraftResponse(sessionId, session.getAnswersRevision(),
        LocalDateTime.now(), 0), null);
  }

  private List<AnswerItem> toItems(List<PracticeAnswerEntity> stored) {
    return stored.stream().map(answer -> {
      if (answer.getAnswerJson() == null || answer.getAnswerJson().isBlank()) {
        return new AnswerItem(answer.getQuestionIndex(), null, List.of(), answer.getUserAnswer());
      }
      Map<String, Object> value = objectMapper.readValue(answer.getAnswerJson(), new TypeReference<>() {});
      Object rawKeys = value.get("selectedKeys");
      if (!(rawKeys instanceof List<?> list) || list.stream().anyMatch(key -> !(key instanceof String))) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "历史答案格式无效，请人工核对");
      }
      List<String> keys = list.stream().map(String.class::cast).toList();
      Object text = value.get("text");
      if (text != null && !(text instanceof String)) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "历史答案格式无效，请人工核对");
      }
      return new AnswerItem(answer.getQuestionIndex(), null, keys, (String) text);
    }).toList();
  }

  public PaperDraftConflict current(long revision, String sessionId) {
    return new PaperDraftConflict(revision, toItems(answers.findBySession_SessionIdOrderByQuestionIndex(sessionId)));
  }
}
