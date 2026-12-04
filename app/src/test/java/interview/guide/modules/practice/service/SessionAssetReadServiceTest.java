package interview.guide.modules.practice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.PaperNode;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.port.PaperAssetPort;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

@ExtendWith(MockitoExtension.class)
class SessionAssetReadServiceTest {

  @Mock
  private InterviewSessionRepository sessionRepository;
  @Mock
  private OwnerScope ownerScope;
  @Mock
  private PaperAssetPort paperAssetPort;

  private final ObjectMapper objectMapper = new ObjectMapper();
  private SessionAssetReadService service;

  @BeforeEach
  void setUp() {
    service = new SessionAssetReadService(
        sessionRepository, ownerScope, objectMapper, paperAssetPort);
  }

  @Test
  void rejectsSessionNotOwnedByCurrentUser() {
    when(ownerScope.currentUserId()).thenReturn(7L);
    when(sessionRepository.findBySessionIdScoped("s1", 7L)).thenReturn(Optional.empty());

    BusinessException error = assertThrows(BusinessException.class,
        () -> service.readForCurrentUser("s1", "a1"));

    assertThat(error.getCode()).isEqualTo(ErrorCode.NOT_FOUND.getCode());
  }

  @Test
  void rejectsNullCurrentUserWithoutQueryingRepository() {
    when(ownerScope.currentUserId()).thenReturn(null);

    BusinessException error = assertThrows(BusinessException.class,
        () -> service.readForCurrentUser("s1", "a1"));

    assertThat(error.getCode()).isEqualTo(ErrorCode.NOT_FOUND.getCode());
    verify(sessionRepository, never()).findBySessionIdScoped(any(), any());
  }

  @Test
  void rejectsAssetNotReferencedByPaperJson() {
    when(ownerScope.currentUserId()).thenReturn(7L);
    when(sessionRepository.findBySessionIdScoped("s1", 7L))
        .thenReturn(Optional.of(session(paperJson())));

    BusinessException error = assertThrows(BusinessException.class,
        () -> service.readForCurrentUser("s1", "not-referenced"));

    assertThat(error.getCode()).isEqualTo(ErrorCode.NOT_FOUND.getCode());
  }

  @Test
  void readsReferencedMaterialAndOptionAssets() {
    when(ownerScope.currentUserId()).thenReturn(7L);
    when(sessionRepository.findBySessionIdScoped("s1", 7L))
        .thenReturn(Optional.of(session(paperJson())));
    when(paperAssetPort.findForRead(10L, "a1"))
        .thenReturn(Optional.of(new PaperAssetPort.Asset("a1", "FIGURE", "STEM", new byte[]{1, 2})));
    when(paperAssetPort.findForRead(10L, "opt1"))
        .thenReturn(Optional.of(
            new PaperAssetPort.Asset("opt1", "OPTION_ITEM", "OPTIONS", new byte[]{3})));

    assertArrayEquals(new byte[]{1, 2}, service.readForCurrentUser("s1", "a1"));
    assertArrayEquals(new byte[]{3}, service.readForCurrentUser("s1", "opt1"));
  }

  private PracticeSessionEntity session(String paperJson) {
    PracticeSessionEntity session = new PracticeSessionEntity();
    session.setResumeId(10L);
    session.setPaperJson(paperJson);
    return session;
  }

  private String paperJson() {
    PaperNode material = new PaperNode(
        "m1", PaperNode.TYPE_MATERIAL, 1, 1, true, "材料", null, "正文",
        new PaperNode.PaperMeta(null, 0, null, List.of("a1"), null, null),
        null, null, List.of());
    InterviewQuestionDTO question = new InterviewQuestionDTO(
        0, "题干", "MYSQL", "MySQL", null, null, null, null, false, null,
        null, null, null, null, 5, "SINGLE_CHOICE",
        List.of(new InterviewQuestionDTO.QuestionOption("A", "选项", "opt1")),
        null, null, null, null, null, null, false);
    PaperNode questionNode = new PaperNode(
        "q1", PaperNode.TYPE_QUESTION, 2, 1, true, null, null, null,
        new PaperNode.PaperMeta(5, 1, null), 0, question, List.of());
    PaperNode root = PaperNode.paper("n0", "试卷", null, List.of(material, questionNode));
    return new PaperTree(PaperTree.CURRENT_VERSION, root).toJson(objectMapper);
  }
}
