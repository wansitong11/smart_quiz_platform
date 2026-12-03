package interview.guide.infrastructure.file;

import interview.guide.common.config.StorageConfigProperties;
import interview.guide.common.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("文件存储服务测试")
class FileStorageServiceTest {

    @Mock
    private S3Client s3Client;

    private FileStorageService fileStorageService;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        StorageConfigProperties storageConfig = new StorageConfigProperties();
        storageConfig.setEndpoint("http://localhost:9000");
        storageConfig.setBucket("smart-quiz");
        fileStorageService = new FileStorageService(s3Client, storageConfig);
    }

    @Test
    @DisplayName("启动检查发现桶不存在时自动创建")
    void shouldCreateBucketWhenMissingOnStartup() {
        when(s3Client.headBucket(any(HeadBucketRequest.class)))
            .thenThrow(S3Exception.builder().statusCode(404).message("bucket not found").build());

        fileStorageService.init();

        verify(s3Client).createBucket(any(CreateBucketRequest.class));
    }

    @Test
    @DisplayName("启动检查发现桶已存在时不重复创建")
    void shouldNotCreateBucketWhenExists() {
        fileStorageService.init();

        verify(s3Client, never()).createBucket(any(CreateBucketRequest.class));
    }

    @Test
    @DisplayName("启动检查遇到非404存储错误时暴露失败")
    void shouldFailFastWhenBucketCheckFails() {
        when(s3Client.headBucket(any(HeadBucketRequest.class)))
            .thenThrow(S3Exception.builder().statusCode(403).message("forbidden").build());

        assertThrows(BusinessException.class, () -> fileStorageService.init());

        verify(s3Client, never()).createBucket(any(CreateBucketRequest.class));
    }

    @Test
    @DisplayName("页图键摘要与字节不一致时拒绝写入")
    void shouldRejectPageKeyWhenDigestMismatchesBytes() {
        byte[] jpeg = "page-one".getBytes(StandardCharsets.UTF_8);
        String actual = fileStorageService.sha256Hex(jpeg);
        String key = "papers/1/pages/task-1/attempt-1/1-" + "0".repeat(64) + ".jpg";

        assertThrows(BusinessException.class,
            () -> fileStorageService.uploadPageImageAtKey(key, jpeg, actual));

        verify(s3Client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    @DisplayName("文件名含正确摘要也不能绕过固定摘要段校验")
    void shouldRejectWhenFilenameContainsActualDigestButKeyDigestDiffers() {
        byte[] data = "material-bytes".getBytes(StandardCharsets.UTF_8);
        String actual = fileStorageService.sha256Hex(data);
        String key = "materials/2026/12/03/report-" + actual
            + "-00000000-0000-0000-0000-000000000000-" + "0".repeat(64);

        assertThrows(BusinessException.class,
            () -> fileStorageService.uploadBytesAtKey(key, data, "application/pdf", actual));

        verify(s3Client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    @DisplayName("登记摘要与字节不一致时拒绝写入")
    void shouldRejectWhenDeclaredDigestMismatchesBytes() {
        byte[] data = "material-bytes".getBytes(StandardCharsets.UTF_8);
        String actual = fileStorageService.sha256Hex(data);
        String key = "materials/2026/12/03/file-00000000-0000-0000-0000-000000000000-" + actual;

        assertThrows(BusinessException.class,
            () -> fileStorageService.uploadBytesAtKey(key, data, "application/pdf", "1".repeat(64)));

        verify(s3Client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    @DisplayName("页图键缺少摘要段时拒绝写入")
    void shouldRejectPageKeyWithoutDigest() {
        byte[] jpeg = "page-one".getBytes(StandardCharsets.UTF_8);
        String actual = fileStorageService.sha256Hex(jpeg);
        String key = "papers/1/pages/task-1/attempt-1/1.jpg";

        assertThrows(BusinessException.class,
            () -> fileStorageService.uploadPageImageAtKey(key, jpeg, actual));

        verify(s3Client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    @DisplayName("元数据匹配但读回内容不一致时拒绝")
    void shouldRejectWhenReadBackContentDiffersEvenIfMetadataMatches() {
        byte[] uploaded = "page-one".getBytes(StandardCharsets.UTF_8);
        byte[] stored = "page-two".getBytes(StandardCharsets.UTF_8);
        String actual = fileStorageService.sha256Hex(uploaded);
        String key = "papers/1/pages/task-1/attempt-1/1-" + actual + ".jpg";

        when(s3Client.headObject(any(HeadObjectRequest.class))).thenReturn(
            HeadObjectResponse.builder()
                .contentLength((long) uploaded.length)
                .metadata(Map.of("sha256", actual))
                .build());
        when(s3Client.getObjectAsBytes(any(GetObjectRequest.class))).thenReturn(
            ResponseBytes.fromByteArray(GetObjectResponse.builder().build(), stored));

        assertThrows(BusinessException.class,
            () -> fileStorageService.uploadPageImageAtKey(key, uploaded, actual));
    }

    @Test
    @DisplayName("同一键用不同内容重试时拒绝，不覆盖已存在对象")
    void shouldRejectDuplicateUploadWithDifferentContent() {
        byte[] first = "page-one".getBytes(StandardCharsets.UTF_8);
        byte[] second = "page-two".getBytes(StandardCharsets.UTF_8);
        String firstSha = fileStorageService.sha256Hex(first);
        String key = "papers/1/pages/task-1/attempt-1/1-" + firstSha + ".jpg";

        assertThrows(BusinessException.class,
            () -> fileStorageService.uploadPageImageAtKey(key, second, firstSha));

        verify(s3Client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    @DisplayName("读回内容与摘要一致时上传成功")
    void shouldAcceptWhenReadBackContentMatches() {
        byte[] data = "page-one".getBytes(StandardCharsets.UTF_8);
        String actual = fileStorageService.sha256Hex(data);
        String key = "papers/1/pages/task-1/attempt-1/1-" + actual + ".jpg";

        when(s3Client.headObject(any(HeadObjectRequest.class))).thenReturn(
            HeadObjectResponse.builder().contentLength((long) data.length).build());
        when(s3Client.getObjectAsBytes(any(GetObjectRequest.class))).thenReturn(
            ResponseBytes.fromByteArray(GetObjectResponse.builder().build(), data));

        String result = fileStorageService.uploadPageImageAtKey(key, data, actual);

        assertEquals(key, result);
        verify(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }
}
