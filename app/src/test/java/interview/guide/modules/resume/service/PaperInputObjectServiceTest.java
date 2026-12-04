package interview.guide.modules.resume.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class PaperInputObjectServiceTest {
  @Test
  @DisplayName("失去执行权时不能登记或上传对象")
  void staleAttemptCannotUpload() {
    FileStorageService storage = mock(FileStorageService.class);
    ResumeRepository papers = mock(ResumeRepository.class);
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TransactionalExecutor transactions = mock(TransactionalExecutor.class);
    doAnswer(invocation -> {
      invocation.<Runnable>getArgument(0).run();
      return null;
    }).when(transactions).runRequiresNew(any(Runnable.class));
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setInputStatus(AsyncTaskStatus.PROCESSING);
    paper.setInputTaskId("task");
    paper.setInputAttemptId("new");
    when(papers.findByIdForUpdate(1L)).thenReturn(Optional.of(paper));
    when(storage.sha256Hex(any())).thenReturn("digest");
    when(storage.pageImageKey(1L, 1, "task", "old", "digest")).thenReturn("key");

    PaperInputObjectService service = new PaperInputObjectService(storage, papers, jdbc, transactions);
    assertThatThrownBy(() -> service.uploadPage(1L, 1, "task", "old", new byte[] {1}))
        .isInstanceOf(BusinessException.class);
    verify(storage, never()).uploadPageImageAtKey(anyString(), any(), anyString());
  }
}
