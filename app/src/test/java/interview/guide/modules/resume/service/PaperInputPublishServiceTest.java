package interview.guide.modules.resume.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.resume.model.PageSource;
import interview.guide.modules.resume.model.PaperPageEntity;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import interview.guide.modules.resume.repository.PaperPageRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class PaperInputPublishServiceTest {
  private final ResumeRepository papers = mock(ResumeRepository.class);
  private final PaperPageRepository pages = mock(PaperPageRepository.class);
  private final PaperAssetRepository assets = mock(PaperAssetRepository.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final PaperInputPublishService service = new PaperInputPublishService(
      papers, pages, assets, mock(PageTextMerger.class), jdbc);

  @Test
  @DisplayName("发布识别路由时持久登记独立任务和归属")
  void registersRecognitionTaskOnPublish() {
    PracticePaperEntity paper = processing();
    paper.setOwnerId(42L);
    when(papers.findByIdForUpdate(1L)).thenReturn(Optional.of(paper));
    when(jdbc.queryForList(any(String.class), eq(String.class), eq(1L), eq("task"), eq("attempt")))
        .thenReturn(List.of("key"));

    service.publish(1L, "task", "attempt", "PDF", true, prepared());

    assertThat(paper.getRecognitionTaskId()).isNotBlank().isNotEqualTo("task");
    assertThat(paper.getRecognitionTaskOwnerId()).isEqualTo(42L);
    verify(papers).save(paper);
  }

  @Test
  @DisplayName("旧执行不能发布页面")
  void oldAttemptCannotPublish() {
    when(papers.findByIdForUpdate(1L)).thenReturn(Optional.of(processing()));
    assertThatThrownBy(() -> service.publish(1L, "task", "old", "PDF", true, prepared()))
        .isInstanceOf(BusinessException.class);
    verify(pages, never()).saveAll(org.mockito.ArgumentMatchers.any());
  }

  @Test
  @DisplayName("已有页面时不删除或重建")
  void existingPagesRequireReview() {
    when(papers.findByIdForUpdate(1L)).thenReturn(Optional.of(processing()));
    when(pages.countByPaperId(1L)).thenReturn(1L);
    assertThatThrownBy(() -> service.publish(1L, "task", "attempt", "PDF", true, prepared()))
        .isInstanceOf(BusinessException.class);
    verify(pages, never()).deleteByPaperId(1L);
  }

  @Test
  @DisplayName("未校验的对象不能发布")
  void unverifiedObjectCannotPublish() {
    when(papers.findByIdForUpdate(1L)).thenReturn(Optional.of(processing()));
    assertThatThrownBy(() -> service.publish(1L, "task", "attempt", "PDF", true, prepared()))
        .isInstanceOf(BusinessException.class);
    verify(pages, never()).saveAll(org.mockito.ArgumentMatchers.any());
  }

  private PracticePaperEntity processing() {
    PracticePaperEntity paper = new PracticePaperEntity();
    paper.setInputStatus(AsyncTaskStatus.PROCESSING);
    paper.setInputTaskId("task");
    paper.setInputAttemptId("attempt");
    return paper;
  }

  private PaperRecognitionService.PreparedInputPages prepared() {
    PaperPageEntity page = new PaperPageEntity();
    page.setPaperId(1L);
    page.setPageNo(1);
    page.setSource(PageSource.IMAGE);
    page.setImageKey("key");
    return new PaperRecognitionService.PreparedInputPages(List.of(page), List.of());
  }
}
