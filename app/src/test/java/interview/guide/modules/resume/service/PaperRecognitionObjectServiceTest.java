package interview.guide.modules.resume.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.resume.model.PageStatus;
import interview.guide.modules.resume.repository.PaperPageRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.jdbc.core.JdbcTemplate;

class PaperRecognitionObjectServiceTest {
  private final FileStorageService storage = mock(FileStorageService.class);
  private final ResumeRepository papers = mock(ResumeRepository.class);
  private final PaperPageRepository pages = mock(PaperPageRepository.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final TransactionalExecutor transactions = mock(TransactionalExecutor.class);
  private final PaperRecognitionObjectService service =
      new PaperRecognitionObjectService(storage, papers, pages, jdbc, transactions);

  @Test
  @DisplayName("登记候选后才上传并标记校验")
  void registersBeforeUploading() {
    PracticePaperEntity paper = currentPaper();
    when(papers.findByIdForUpdate(1L)).thenReturn(Optional.of(paper));
    when(pages.existsByPaperIdAndPageNoAndStatusAndRecognitionAttemptId(
        1L, 2, PageStatus.PROCESSING, "page-attempt")).thenReturn(true);
    when(storage.sha256Hex(any())).thenReturn("digest");
    when(storage.generateStorageKey(anyString(), anyString(), anyString())).thenReturn("key");
    when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
    doAnswer(invocation -> {
      invocation.<Runnable>getArgument(0).run();
      return null;
    }).when(transactions).runRequiresNew(any(Runnable.class));
    when(transactions.callRequiresNew(any())).thenAnswer(invocation ->
        invocation.<Supplier<Long>>getArgument(0).get());
    when(jdbc.queryForObject(anyString(), any(Class.class), any())).thenReturn(1L);

    assertThat(service.uploadAsset(1L, 2, "task", "attempt", 42L,
        "page-attempt", "figure.jpg", new byte[] {1})).isEqualTo("key");

    InOrder order = inOrder(jdbc, storage);
    order.verify(jdbc).update(startsWith("INSERT"), any(Object[].class));
    order.verify(storage).uploadBytesAtKey(anyString(), any(), anyString(), anyString());
    order.verify(jdbc).update(startsWith("UPDATE"), any(Object[].class));
  }

  @Test
  @DisplayName("父执行代次失效时不登记也不上传")
  void rejectsStaleParentBeforeUpload() {
    when(papers.findByIdForUpdate(1L)).thenReturn(Optional.of(currentPaper()));
    when(storage.sha256Hex(any())).thenReturn("digest");
    when(storage.generateStorageKey(anyString(), anyString(), anyString())).thenReturn("key");
    doAnswer(invocation -> {
      invocation.<Runnable>getArgument(0).run();
      return null;
    }).when(transactions).runRequiresNew(any(Runnable.class));
    when(transactions.callRequiresNew(any())).thenAnswer(invocation ->
        invocation.<Supplier<Long>>getArgument(0).get());

    assertThatThrownBy(() -> service.uploadAsset(1L, 2, "task", "old", 42L,
        "page-attempt", "figure.jpg", new byte[] {1})).isInstanceOf(BusinessException.class);
    verify(storage, never()).uploadBytesAtKey(anyString(), any(), anyString(), anyString());
    verify(jdbc, never()).update(anyString(), any(Object[].class));
  }

  private PracticePaperEntity currentPaper() {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setOwnerId(42L);
    paper.setRecognitionTaskOwnerId(42L);
    paper.setRecognitionTaskId("task");
    paper.setRecognitionAttemptId("attempt");
    paper.setRecognitionStatus(RecognitionStatus.PROCESSING);
    return paper;
  }
}
