package interview.guide.modules.resume.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.infrastructure.file.ContentTypeDetectionService;
import interview.guide.infrastructure.file.FileHashService;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

@ExtendWith(MockitoExtension.class)
class PaperUploadOwnerTest {
  @Mock private OwnerScope ownerScope;
  @Mock private ResumeRepository papers;
  @Mock private FileHashService hashes;
  @Mock private ContentTypeDetectionService contentTypes;
  @InjectMocks private PaperRecognitionService service;

  @Test
  @DisplayName("试卷查重始终限定当前用户")
  void deduplicatesWithinCurrentOwner() {
    MockMultipartFile file = new MockMultipartFile("files", "paper.txt", "text/plain", new byte[] {1});
    PracticePaperEntity existing = new PracticePaperEntity();
    existing.setId(10L);
    existing.setPageCount(0);
    existing.setInputStatus(AsyncTaskStatus.PENDING);
    when(ownerScope.currentUserId()).thenReturn(42L);
    when(contentTypes.detectContentType(any(byte[].class), anyString())).thenReturn("text/plain");
    when(hashes.calculateHash(any(byte[].class))).thenReturn("hash");
    when(papers.findByFileHashScoped("hash", 42L)).thenReturn(Optional.of(existing));

    assertThat(service.upload(List.of(file)).paperId()).isEqualTo(10L);
    verify(ownerScope, never()).effectiveOwnerId();
  }

  @Test
  @DisplayName("缺少用户身份时不创建试卷")
  void rejectsMissingOwner() {
    when(ownerScope.currentUserId()).thenReturn(null);
    assertThatThrownBy(() -> service.upload(List.of())).isInstanceOf(BusinessException.class);
    verify(papers, never()).save(any());
  }

  @Test
  @DisplayName("管理员全局读取范围不能用于编辑他人的试卷")
  void rejectsEditingAnotherOwnersPaper() {
    when(ownerScope.currentUserId()).thenReturn(42L);
    when(papers.findByIdScoped(10L, 42L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.updatePageText(10L, 1, "text"))
        .isInstanceOf(BusinessException.class);
    verify(ownerScope, never()).effectiveOwnerId();
  }
}
