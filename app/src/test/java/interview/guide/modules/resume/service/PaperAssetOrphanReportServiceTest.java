package interview.guide.modules.resume.service;

import interview.guide.modules.resume.model.PaperAssetEntity;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import java.sql.ResultSet;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("素材孤儿报告按父对象精确归属")
class PaperAssetOrphanReportServiceTest {
  private final PaperAssetRepository assets = mock(PaperAssetRepository.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final PaperAssetOrphanReportService service = new PaperAssetOrphanReportService(assets, jdbc);

  @ParameterizedTest
  @ValueSource(strings = {"PUBLISHED", "UPLOADED"})
  @DisplayName("同页多图只认父对象键，旧已上传候选可报告归属但不算完整")
  void mapsExactParentObjectOnMultiImagePage(String state) throws Exception {
    PaperAssetEntity parent = parent();
    PaperAssetEntity tile = tile();
    when(assets.findByPaperIdOrderByIdAsc(1L)).thenReturn(List.of(parent, tile));
    when(jdbc.query(startsWith("SELECT object_key, page_attempt_id"), any(RowMapper.class), eq(1L)))
        .thenAnswer(invocation -> {
          RowMapper<?> mapper = invocation.getArgument(1);
          return List.of(mapper.mapRow(origin("other-object", "same-page-attempt", "other-task", state), 0),
              mapper.mapRow(origin("parent-object", "same-page-attempt", "correct-task", state), 1));
        });

    var reports = service.report(1L);
    var report = reports.stream().filter(row -> "PARENT_ASSET".equals(row.source())).findFirst().orElseThrow();

    assertThat(report.taskId()).isEqualTo("correct-task");
    assertThat(report.ownerId()).isEqualTo(42L);
    assertThat(report.metadataComplete()).isEqualTo("PUBLISHED".equals(state));
    verify(jdbc, never()).update(anyString(), any(Object[].class));
    verify(assets, never()).save(any());
  }

  @Test
  @DisplayName("父对象相同但页执行代次不同不得猜测归属")
  void wrongPageAttemptIsUnproven() throws Exception {
    when(assets.findByPaperIdOrderByIdAsc(1L)).thenReturn(List.of(parent(), tile()));
    when(jdbc.query(startsWith("SELECT object_key, page_attempt_id"), any(RowMapper.class), eq(1L)))
        .thenAnswer(invocation -> List.of(invocation.<RowMapper<?>>getArgument(1)
            .mapRow(origin("parent-object", "wrong-attempt", "task", "PUBLISHED"), 0)));

    var report = service.report(1L).stream()
        .filter(row -> "PARENT_ASSET".equals(row.source())).findFirst().orElseThrow();

    assertThat(report.taskId()).isNull();
    assertThat(report.ownerId()).isNull();
    assertThat(report.metadataComplete()).isFalse();
  }

  private ResultSet origin(String objectKey, String pageAttempt, String task, String state) throws Exception {
    ResultSet result = mock(ResultSet.class);
    when(result.getString(1)).thenReturn(objectKey);
    when(result.getString(2)).thenReturn(pageAttempt);
    when(result.getString(3)).thenReturn(task);
    when(result.getString(4)).thenReturn("recognition-attempt");
    when(result.getLong(5)).thenReturn(42L);
    when(result.getString(6)).thenReturn(state);
    return result;
  }

  private PaperAssetEntity parent() {
    PaperAssetEntity parent = new PaperAssetEntity();
    parent.setPaperId(1L);
    parent.setAssetKey("parent");
    parent.setStorageKey("parent-object");
    parent.setSourceAttemptId("same-page-attempt");
    parent.setKind("OPTION_ROW");
    return parent;
  }

  private PaperAssetEntity tile() {
    PaperAssetEntity tile = new PaperAssetEntity();
    tile.setPaperId(1L);
    tile.setAssetKey("parent:A");
    tile.setParentKey("parent");
    tile.setStorageKey("tile-object");
    tile.setKind("OPTION_ITEM");
    tile.setSourceAttemptId("same-page-attempt");
    tile.setContentSha256("a".repeat(64));
    tile.setContentLength(1L);
    tile.setStatus("ORPHANED");
    tile.setOrphanReason("SUPERSEDED");
    return tile;
  }
}
