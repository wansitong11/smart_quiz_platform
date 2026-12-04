package interview.guide.modules.resume.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.infrastructure.file.FileHashService;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

@ExtendWith(MockitoExtension.class)
class ResumeUploadOwnerTest {
  @Mock private OwnerScope ownerScope;
  @Mock private ResumeRepository papers;
  @Mock private FileHashService hashes;
  @InjectMocks private ResumePersistenceService service;

  @Test
  @DisplayName("简历查重只查询当前用户")
  void deduplicatesWithinCurrentOwner() {
    MockMultipartFile file = new MockMultipartFile("file", "resume.txt", "text/plain", new byte[] {1});
    when(ownerScope.currentUserId()).thenReturn(42L);
    when(hashes.calculateHash(file)).thenReturn("hash");
    when(papers.findByFileHashScoped("hash", 42L)).thenReturn(Optional.empty());

    assertThat(service.findExistingResume(file)).isEmpty();
    verify(ownerScope, never()).effectiveOwnerId();
  }

  @Test
  @DisplayName("相同文件由不同用户上传时分别查找各自记录")
  void differentOwnersDoNotShareDuplicate() {
    MockMultipartFile file = new MockMultipartFile("file", "resume.txt", "text/plain", new byte[] {1});
    PracticePaperEntity first = new PracticePaperEntity();
    PracticePaperEntity second = new PracticePaperEntity();
    when(ownerScope.currentUserId()).thenReturn(42L, 43L);
    when(hashes.calculateHash(file)).thenReturn("hash");
    when(papers.findByFileHashScoped("hash", 42L)).thenReturn(Optional.of(first));
    when(papers.findByFileHashScoped("hash", 43L)).thenReturn(Optional.of(second));

    assertThat(service.findExistingResume(file)).get().isSameAs(first);
    assertThat(service.findExistingResume(file)).get().isSameAs(second);
  }

  @Test
  @DisplayName("简历写入要求有效用户")
  void rejectsMissingOwner() {
    when(ownerScope.currentUserId()).thenReturn(null);
    MockMultipartFile file = new MockMultipartFile("file", new byte[] {1});
    assertThatThrownBy(() -> service.saveResume(file, "text", "key", "url"))
        .isInstanceOf(BusinessException.class);
    verify(papers, never()).save(any(PracticePaperEntity.class));
  }
}
