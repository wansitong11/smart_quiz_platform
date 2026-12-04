package interview.guide.infrastructure.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.config.StorageConfigProperties;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Object;

@ExtendWith(MockitoExtension.class)
class FileStorageServiceListObjectsTest {

  @Mock
  private S3Client s3Client;

  private FileStorageService service;

  @BeforeEach
  void setUp() {
    StorageConfigProperties config = new StorageConfigProperties();
    config.setBucket("bucket");
    service = new FileStorageService(s3Client, config);
  }

  @Test
  void mapsPageAndPassesPrefixCursorAndLimit() {
    Instant time = Instant.parse("2026-12-04T00:00:00Z");
    ListObjectsV2Response response = ListObjectsV2Response.builder()
        .contents(
            S3Object.builder().key("papers/7/pages/t1/a1/1-x.jpg").size(12L)
                .lastModified(time).eTag("etag-1").build(),
            S3Object.builder().key("papers/7/pages/t1/a1/2-y.jpg").size(34L)
                .lastModified(time).eTag("etag-2").build())
        .isTruncated(true)
        .nextContinuationToken("next-token")
        .build();
    when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(response);

    var page = service.listObjects("papers/7/pages/t1/", "cursor-1", 50);

    assertThat(page.truncated()).isTrue();
    assertThat(page.nextContinuationToken()).isEqualTo("next-token");
    assertThat(page.objects()).extracting(FileStorageService.StorageObject::key)
        .containsExactly("papers/7/pages/t1/a1/1-x.jpg", "papers/7/pages/t1/a1/2-y.jpg");
    assertThat(page.objects().get(0).size()).isEqualTo(12L);
    assertThat(page.objects().get(0).lastModified()).isEqualTo(time);
    assertThat(page.objects().get(0).etag()).isEqualTo("etag-1");

    ArgumentCaptor<ListObjectsV2Request> captor =
        ArgumentCaptor.forClass(ListObjectsV2Request.class);
    verify(s3Client).listObjectsV2(captor.capture());
    assertThat(captor.getValue().bucket()).isEqualTo("bucket");
    assertThat(captor.getValue().prefix()).isEqualTo("papers/7/pages/t1/");
    assertThat(captor.getValue().maxKeys()).isEqualTo(50);
    assertThat(captor.getValue().continuationToken()).isEqualTo("cursor-1");
  }

  @Test
  void rejectsBlankPrefix() {
    BusinessException error = assertThrows(BusinessException.class,
        () -> service.listObjects("  ", null, 10));

    assertThat(error.getCode()).isEqualTo(ErrorCode.BAD_REQUEST.getCode());
  }
}
