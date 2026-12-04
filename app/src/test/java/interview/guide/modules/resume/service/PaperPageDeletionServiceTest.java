package interview.guide.modules.resume.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.RecognitionStatus;
import interview.guide.modules.resume.model.PaperPageEntity;
import interview.guide.modules.resume.repository.PaperPageRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("删页保留历史对象与同步重排")
class PaperPageDeletionServiceTest {
  private final ResumeRepository papers = mock(ResumeRepository.class);
  private final PaperPageRepository pages = mock(PaperPageRepository.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final PaperContentGuard guard = mock(PaperContentGuard.class);
  private final PaperPageDeletionService service = new PaperPageDeletionService(papers, pages, jdbc, guard);

  @Test
  @DisplayName("先锁试卷再软标资产和候选，页号两段重排后返回原图报告")
  void locksAndReordersWithoutDeletingObjects() {
    paper(RecognitionStatus.NEEDS_REVIEW);
    PaperPageEntity page = new PaperPageEntity();
    page.setImageKey("historical-image");
    when(pages.findByPaperIdAndPageNo(1L, 2)).thenReturn(Optional.of(page));
    when(pages.countByPaperId(1L)).thenReturn(3L, 2L);

    var result = service.delete(1L, 2, 42L);

    assertThat(result.imageKey()).isEqualTo("historical-image");
    assertThat(result.pageCount()).isEqualTo(2);
    var order = inOrder(papers, guard, jdbc, pages);
    order.verify(papers).findByIdForUpdate(1L);
    order.verify(guard).prepareForContentChange(1L);
    order.verify(jdbc).update(startsWith("UPDATE paper_assets SET page_no = NULL"), eq(1L), eq(2));
    order.verify(jdbc).update(startsWith("UPDATE paper_recognition_object_candidates SET page_no = NULL"),
        eq(1L), eq(2));
    order.verify(pages).delete(page);
    order.verify(pages).flush();
    order.verify(pages).shiftPageNumbersUp(1L, 2);
    order.verify(pages).restoreShiftedPageNumbers(1L);
    order.verify(papers).incrementContentRevision(eq(1L), any());
  }

  @Test
  @DisplayName("管理员读全局范围不能删他人页面")
  void wrongOwnerCannotDelete() {
    paper(RecognitionStatus.NEEDS_REVIEW);

    assertThatThrownBy(() -> service.delete(1L, 2, 99L)).isInstanceOf(BusinessException.class);

    verify(guard, never()).prepareForContentChange(any());
    verify(jdbc, never()).update(anyString(), any(Object[].class));
    verify(pages, never()).delete(any());
  }

  @ParameterizedTest
  @EnumSource(value = RecognitionStatus.class, names = {"PENDING", "PROCESSING", "EXTRACTING"})
  @DisplayName("识别或切题中不得删页")
  void inFlightCannotDelete(RecognitionStatus status) {
    paper(status);

    assertThatThrownBy(() -> service.delete(1L, 2, 42L)).isInstanceOf(BusinessException.class);

    verify(jdbc, never()).update(anyString(), any(Object[].class));
    verify(pages, never()).delete(any());
  }

  private void paper(RecognitionStatus status) {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setOwnerId(42L);
    paper.setRecognitionStatus(status);
    when(papers.findByIdForUpdate(1L)).thenReturn(Optional.of(paper));
  }
}
