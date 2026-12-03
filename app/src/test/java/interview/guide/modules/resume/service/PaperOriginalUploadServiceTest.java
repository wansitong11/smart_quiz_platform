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
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.resume.model.PaperInputFileEntity;
import interview.guide.modules.resume.repository.PaperInputFileRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class PaperOriginalUploadServiceTest {
  @Test
  @DisplayName("重传内容不匹配时不能接管或上传")
  void differentContentCannotTakeOver() {
    ResumeRepository papers = mock(ResumeRepository.class);
    PaperInputFileRepository files = mock(PaperInputFileRepository.class);
    FileStorageService storage = mock(FileStorageService.class);
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TransactionalExecutor transactions = new TransactionalExecutor();
    PracticePaperEntity current = new PracticePaperEntity();
    current.setOwnerId(42L);
    current.setInputTaskId("task");
    current.setInputUploadStatus("UPLOAD_PREPARING");
    when(papers.findByIdForUpdate(1L)).thenReturn(Optional.of(current));
    PaperInputFileEntity file = new PaperInputFileEntity();
    file.setStorageKey("key");
    when(files.findByPaperIdOrderBySeqAsc(1L)).thenReturn(List.of(file));
    when(storage.sha256Hex(any())).thenReturn("different");
    var service = new PaperOriginalUploadService(papers, files, storage, jdbc, transactions);
    var part = new PaperOriginalUploadService.UploadPart("paper.pdf", "application/pdf", new byte[] {1});

    assertThatThrownBy(() -> service.takeOver(1L, 42L, List.of(part)))
        .isInstanceOf(BusinessException.class);
    verify(storage, never()).uploadBytesAtKey(anyString(), any(), anyString(), anyString());
    verify(papers, never()).save(any());
  }

  @Test
  @DisplayName("旧上传代次不能将原文件标记为就绪")
  void staleUploadCannotPublish() {
    ResumeRepository papers = mock(ResumeRepository.class);
    PaperInputFileRepository files = mock(PaperInputFileRepository.class);
    FileStorageService storage = mock(FileStorageService.class);
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TransactionalExecutor transactions = mock(TransactionalExecutor.class);
    doAnswer(invocation -> {
      invocation.<Runnable>getArgument(0).run();
      return null;
    }).when(transactions).runRequiresNew(any(Runnable.class));
    PracticePaperEntity current = new PracticePaperEntity();
    current.setInputTaskId("task");
    current.setInputUploadAttemptId("new");
    current.setInputUploadStatus("UPLOAD_PREPARING");
    when(papers.findByIdForUpdate(1L)).thenReturn(Optional.of(current));
    var candidate = new PaperOriginalUploadService.Candidate("key", "digest", 1);
    var batch = new PaperOriginalUploadService.UploadBatch(1L, "task", "old", List.of(candidate));
    var part = new PaperOriginalUploadService.UploadPart("paper.pdf", "application/pdf", new byte[] {1});

    var service = new PaperOriginalUploadService(papers, files, storage, jdbc, transactions);
    assertThatThrownBy(() -> service.upload(batch, List.of(part))).isInstanceOf(BusinessException.class);
    verify(jdbc, never()).update(anyString(), any(), any(), any(), any(), any(), any());
    verify(papers, never()).save(any());
  }
}
