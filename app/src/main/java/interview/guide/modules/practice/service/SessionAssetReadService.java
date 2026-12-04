package interview.guide.modules.practice.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.PaperNode;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.port.PaperAssetPort;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 历史会话素材只读入口：只有会话归属人本人可以读取，且素材必须被该会话的试卷结构引用。
 * <p>
 * 不跟随管理员 {@code ?scope=all} 的全局读权限：素材读取按会话归属人校验，避免越权读取他人会话的原图。
 * 引用校验基于 {@code paper_json} 的结构化字段（节点 assetIds 与选项 assetId），不做字符串包含判断。
 * </p>
 */
@Service
public class SessionAssetReadService {

  private final InterviewSessionRepository sessionRepository;
  private final OwnerScope ownerScope;
  private final ObjectMapper objectMapper;
  private final PaperAssetPort paperAssetPort;

  public SessionAssetReadService(InterviewSessionRepository sessionRepository,
                                 OwnerScope ownerScope,
                                 ObjectMapper objectMapper,
                                 PaperAssetPort paperAssetPort) {
    this.sessionRepository = sessionRepository;
    this.ownerScope = ownerScope;
    this.objectMapper = objectMapper;
    this.paperAssetPort = paperAssetPort;
  }

  /**
   * 读取当前登录用户自己会话引用的任意状态素材。
   *
   * @return 原图字节；会话不存在、不属于当前用户、素材未被引用或素材不存在时统一抛 404
   */
  public byte[] readForCurrentUser(String sessionId, String assetKey) {
    Long userId = ownerScope.currentUserId();
    // 没有登录上下文时不允许按“管理员查全部”读取会话素材：统一按不存在处理，
    // 避免 findBySessionIdScoped 把 ownerId=null 解释成跨用户读取。
    if (userId == null) {
      throw notFound();
    }
    PracticeSessionEntity session = sessionRepository
        .findBySessionIdScoped(sessionId, userId)
        .orElseThrow(SessionAssetReadService::notFound);
    Long paperId = session.getResumeId();
    if (paperId == null) {
      throw notFound();
    }
    if (!referencedAssetIds(session.getPaperJson()).contains(assetKey)) {
      throw notFound();
    }
    return paperAssetPort.findForRead(paperId, assetKey)
        .map(PaperAssetPort.Asset::bytes)
        .orElseThrow(SessionAssetReadService::notFound);
  }

  private Set<String> referencedAssetIds(String paperJson) {
    if (paperJson == null || paperJson.isBlank()) {
      throw notFound();
    }
    PaperTree tree;
    try {
      tree = PaperTree.parse(objectMapper, paperJson);
    } catch (BusinessException exception) {
      throw notFound();
    }
    Set<String> assetIds = new LinkedHashSet<>();
    collect(tree.root(), assetIds);
    return assetIds;
  }

  private static void collect(PaperNode node, Set<String> assetIds) {
    if (node == null) {
      return;
    }
    if (node.meta() != null && node.meta().assetIds() != null) {
      assetIds.addAll(node.meta().assetIds());
    }
    InterviewQuestionDTO question = node.question();
    if (question != null && question.options() != null) {
      for (InterviewQuestionDTO.QuestionOption option : question.options()) {
        if (option.assetId() != null && !option.assetId().isBlank()) {
          assetIds.add(option.assetId());
        }
      }
    }
    for (PaperNode child : node.safeChildren()) {
      collect(child, assetIds);
    }
  }

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.NOT_FOUND, "资源不存在或无权访问");
  }
}
