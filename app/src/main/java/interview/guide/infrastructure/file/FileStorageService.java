package interview.guide.infrastructure.file;

import interview.guide.common.config.StorageConfigProperties;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.sourceforge.pinyin4j.PinyinHelper;
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType;
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat;
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType;
import net.sourceforge.pinyin4j.format.exception.BadHanyuPinyinOutputFormatCombination;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 文件存储服务
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileStorageService {

    private static final int DEFAULT_LIST_LIMIT = 200;
    private static final int MAX_LIST_KEYS = 1000;

    private final S3Client s3Client;
    private final StorageConfigProperties storageConfig;

    /**
     * 存储对象的最小只读视图，供 dry-run 审计报告使用。
     */
    public record StorageObject(String key, long size, Instant lastModified, String etag) {
    }

    /**
     * 只读分页列举结果；{@code nextContinuationToken} 为空表示没有下一页。
     */
    public record StorageObjectPage(List<StorageObject> objects, String nextContinuationToken,
                                    boolean truncated) {
    }

    @PostConstruct
    public void init() {
        if (!storageConfig.isAutoCreateBucket()) {
            log.info("存储桶启动检查已关闭: bucket={}", storageConfig.getBucket());
            return;
        }
        ensureBucketExists();
    }

    /**
     * 上传简历文件
     */
    public String uploadResume(MultipartFile file) {
        return uploadFile(file, "resumes");
    }

    /**
     * 只读分页列举指定前缀下的对象，仅供 dry-run 报告使用，不做删除或覆盖。
     *
     * @param prefix            必填，例如 {@code papers/7/pages/task-1/}
     * @param continuationToken 上一页返回的 token；首页传 null
     * @param maxKeys           期望条数，默认 200，最大 1000
     */
    public StorageObjectPage listObjects(String prefix, String continuationToken, Integer maxKeys) {
        if (prefix == null || prefix.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "列举前缀不能为空");
        }
        int limit = maxKeys == null
            ? DEFAULT_LIST_LIMIT
            : Math.max(1, Math.min(maxKeys, MAX_LIST_KEYS));
        ListObjectsV2Request request = ListObjectsV2Request.builder()
            .bucket(storageConfig.getBucket())
            .prefix(prefix)
            .maxKeys(limit)
            .continuationToken(continuationToken == null || continuationToken.isBlank()
                ? null : continuationToken)
            .build();
        try {
            ListObjectsV2Response response = s3Client.listObjectsV2(request);
            List<StorageObject> objects = response.contents() == null
                ? List.of()
                : response.contents().stream()
                    .map(FileStorageService::toStorageObject)
                    .toList();
            return new StorageObjectPage(objects, response.nextContinuationToken(),
                Boolean.TRUE.equals(response.isTruncated()));
        } catch (S3Exception e) {
            log.error("列举对象失败: prefix={}, error={}", prefix, e.getMessage(), e);
            throw new BusinessException(ErrorCode.STORAGE_LIST_FAILED,
                "对象列举失败: " + e.getMessage());
        }
    }

    private static StorageObject toStorageObject(S3Object object) {
        return new StorageObject(object.key(),
            object.size() == null ? -1L : object.size(),
            object.lastModified(),
            object.eTag());
    }

    /**
     * 删除简历文件
     */
    public void deleteResume(String fileKey) {
        deleteFile(fileKey);
    }

    /**
     * 上传知识库文件
     */
    public String uploadKnowledgeBase(MultipartFile file) {
        return uploadFile(file, "knowledgebases");
    }

    /**
     * 上传字节数组（用于逐页渲染后的 JPEG、识别上传的原始文件）。
     */
    public String uploadBytes(byte[] data, String filename, String contentType, String prefix) {
        String fileKey = generateFileKey(filename, prefix);
        try {
            PutObjectRequest putRequest = PutObjectRequest.builder()
                .bucket(storageConfig.getBucket())
                .key(fileKey)
                .contentType(contentType)
                .contentLength((long) data.length)
                .build();
            s3Client.putObject(putRequest, RequestBody.fromBytes(data));
            log.info("字节文件上传成功: {} -> {} ({} bytes)", filename, fileKey, data.length);
            return fileKey;
        } catch (S3Exception e) {
            log.error("上传字节文件到RustFS失败: {}", e.getMessage(), e);
            throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED, "文件存储失败: " + e.getMessage());
        }
    }

    /** 按调用方给定的键上传：键可先持久登记，再上传，避免上传成功但返回前崩溃导致无法登记。 */
    public String uploadBytesAtKey(String fileKey, byte[] data, String contentType, String contentSha256) {
        byte[] snapshot = data.clone();
        requireContentMatch(fileKey, null, snapshot, contentSha256);
        putObject(fileKey, snapshot, contentType, contentSha256);
        verifyUploaded(fileKey, snapshot.length, contentSha256);
        return fileKey;
    }

    /** 只生成文件键、不上传，供调用方先登记候选。 */
    public String generateStorageKey(String filename, String prefix) {
        return generateFileKey(filename, prefix);
    }

    /** 生成绑定内容的素材键：完整 UUID 保证唯一，摘要段用于上传时校验。 */
    public String generateStorageKey(String filename, String prefix, String contentSha256) {
        LocalDateTime now = LocalDateTime.now();
        String datePath = now.format(DATE_PATH_FORMAT);
        String uuid = UUID.randomUUID().toString();
        String safeName = sanitizeFilename(filename);
        return String.format("%s/%s/%s-%s-%s", prefix, datePath, safeName, uuid, contentSha256);
    }

    /** 计算内容的 SHA-256 十六进制摘要，用于内容寻址键和上传后校验。 */
    public String sha256Hex(byte[] data) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** 页图 key 带随机后缀：删页重排页码后不会与其它页的 key 冲突。 */
    public String uploadPageImage(Long paperId, int pageNo, byte[] jpeg) {
        String fileKey = pageImageKey(paperId, pageNo);
        try {
            PutObjectRequest putRequest = PutObjectRequest.builder()
                .bucket(storageConfig.getBucket())
                .key(fileKey)
                .contentType("image/jpeg")
                .contentLength((long) jpeg.length)
                .build();
            s3Client.putObject(putRequest, RequestBody.fromBytes(jpeg));
            return fileKey;
        } catch (S3Exception e) {
            log.error("上传页图失败: paperId={}, pageNo={}, error={}", paperId, pageNo, e.getMessage(), e);
            throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED, "页图存储失败");
        }
    }

    public String pageImageKey(Long paperId, int pageNo) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return String.format("papers/%d/pages/%d-%s.jpg", paperId, pageNo, suffix);
    }

    /** 页图按内容寻址：同内容同键、幂等；不同内容必得不同键，迟到上传不会覆盖已发布对象。 */
    public String pageImageKey(Long paperId, int pageNo, String taskId, String attemptId, String contentSha256) {
        return String.format("papers/%d/pages/%s/%s/%d-%s.jpg",
            paperId, taskId, attemptId, pageNo, contentSha256);
    }

    /** 上传页图：先生成内容摘要、登记键，再按该键上传并校验。 */
    public String uploadPageImage(Long paperId, int pageNo, String taskId, String attemptId, byte[] jpeg) {
        String sha256 = sha256Hex(jpeg);
        return uploadPageImageAtKey(pageImageKey(paperId, pageNo, taskId, attemptId, sha256), jpeg, sha256);
    }

    /** 按调用方给定的内容寻址键上传页图，强制校验字节、登记摘要与键三者一致。 */
    public String uploadPageImageAtKey(String fileKey, byte[] jpeg, String contentSha256) {
        byte[] snapshot = jpeg.clone();
        requireContentMatch(fileKey, ".jpg", snapshot, contentSha256);
        putObject(fileKey, snapshot, "image/jpeg", contentSha256);
        verifyUploaded(fileKey, snapshot.length, contentSha256);
        return fileKey;
    }

    private void requireContentMatch(String fileKey, String keySuffix, byte[] data, String declaredSha256) {
        String actualSha256 = sha256Hex(data);
        if (declaredSha256 == null || !actualSha256.equalsIgnoreCase(declaredSha256)) {
            throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED,
                "上传摘要与数据不一致: " + fileKey);
        }
        String keySha256 = extractKeyDigest(fileKey, keySuffix);
        if (!keySha256.equalsIgnoreCase(actualSha256)) {
            throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED,
                "对象键与内容摘要不匹配: " + fileKey);
        }
    }

    /** 从键的固定末尾解析摘要：页图去掉 .jpg，素材摘要固定在最后一段，前面的用户文件名无法影响。 */
    private String extractKeyDigest(String fileKey, String keySuffix) {
        String core = fileKey;
        if (keySuffix != null) {
            if (!fileKey.endsWith(keySuffix)) {
                throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED,
                    "对象键格式不合法: " + fileKey);
            }
            core = fileKey.substring(0, fileKey.length() - keySuffix.length());
        }
        int separator = core.lastIndexOf('-');
        if (separator < 0 || separator == core.length() - 1) {
            throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED,
                "对象键缺少内容摘要: " + fileKey);
        }
        String keySha256 = core.substring(separator + 1);
        if (!keySha256.matches("[0-9a-fA-F]{64}")) {
            throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED,
                "对象键摘要格式不合法: " + fileKey);
        }
        return keySha256;
    }

    private void putObject(String fileKey, byte[] data, String contentType, String contentSha256) {
        try {
            PutObjectRequest putRequest = PutObjectRequest.builder()
                .bucket(storageConfig.getBucket())
                .key(fileKey)
                .contentType(contentType)
                .contentLength((long) data.length)
                .metadata(Map.of("sha256", contentSha256))
                .build();
            s3Client.putObject(putRequest, RequestBody.fromBytes(data));
            log.info("字节文件上传成功: {} ({} bytes)", fileKey, data.length);
        } catch (S3Exception e) {
            log.error("上传字节文件到RustFS失败: key={}, error={}", fileKey, e.getMessage(), e);
            throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED, "文件存储失败: " + e.getMessage());
        }
    }

    private void verifyUploaded(String fileKey, long expectedLength, String expectedSha256) {
        try {
            HeadObjectResponse head = s3Client.headObject(HeadObjectRequest.builder()
                .bucket(storageConfig.getBucket())
                .key(fileKey)
                .build());
            long actualLength = head.contentLength() == null ? -1L : head.contentLength();
            if (actualLength != expectedLength) {
                throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED,
                    "上传长度校验失败: " + fileKey);
            }
            String actualSha256 = head.metadata() == null ? null : head.metadata().get("sha256");
            if (actualSha256 != null && !actualSha256.equalsIgnoreCase(expectedSha256)) {
                throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED,
                    "上传摘要校验失败: " + fileKey);
            }
            byte[] stored = s3Client.getObjectAsBytes(GetObjectRequest.builder()
                .bucket(storageConfig.getBucket())
                .key(fileKey)
                .build()).asByteArray();
            if (stored.length != expectedLength || !sha256Hex(stored).equalsIgnoreCase(expectedSha256)) {
                throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED,
                    "上传内容校验失败: " + fileKey);
            }
            if (actualSha256 == null) {
                log.warn("对象未返回 sha256 元数据，已按实际内容校验: {}", fileKey);
            }
        } catch (S3Exception e) {
            log.error("上传后校验失败: key={}, error={}", fileKey, e.getMessage(), e);
            throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED, "上传校验失败: " + fileKey);
        }
    }
    public void deleteIfExists(String fileKey) {
        deleteFile(fileKey);
    }

    /**
     * 删除知识库文件
     */
    public void deleteKnowledgeBase(String fileKey) {
        deleteFile(fileKey);
    }

    /**
     * 下载文件（通用方法）
     *
     * @param fileKey 文件存储键
     * @return 文件字节数组
     */
    public byte[] downloadFile(String fileKey) {
        if (!fileExists(fileKey)) {
            throw new BusinessException(ErrorCode.STORAGE_DOWNLOAD_FAILED, "文件不存在: " + fileKey);
        }

        try {
            GetObjectRequest getRequest = GetObjectRequest.builder()
                    .bucket(storageConfig.getBucket())
                    .key(fileKey)
                    .build();
            return s3Client.getObjectAsBytes(getRequest).asByteArray();
        } catch (S3Exception e) {
            log.error("下载文件失败: {} - {}", fileKey, e.getMessage(), e);
            throw new BusinessException(ErrorCode.STORAGE_DOWNLOAD_FAILED, "文件下载失败: " + e.getMessage());
        }
    }

    private static final DateTimeFormatter DATE_PATH_FORMAT = DateTimeFormatter.ofPattern("yyyy/MM/dd");

    /**
     * 通用文件上传方法
     */
    private String uploadFile(MultipartFile file, String prefix) {
        String originalFilename = file.getOriginalFilename();
        String fileKey = generateFileKey(originalFilename, prefix);

        try {
            PutObjectRequest putRequest = PutObjectRequest.builder()
                    .bucket(storageConfig.getBucket())
                    .key(fileKey)
                    .contentType(file.getContentType())
                    .contentLength(file.getSize())
                    .build();

            s3Client.putObject(putRequest, RequestBody.fromInputStream(file.getInputStream(), file.getSize()));
            log.info("文件上传成功: {} -> {}", originalFilename, fileKey);
            return fileKey;
        } catch (IOException e) {
            log.error("读取上传文件失败: {}", e.getMessage(), e);
            throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED, "文件读取失败");
        } catch (S3Exception e) {
            log.error("上传文件到RustFS失败: {}", e.getMessage(), e);
            throw new BusinessException(ErrorCode.STORAGE_UPLOAD_FAILED, "文件存储失败: " + e.getMessage());
        }
    }

    /**
     * 检查文件是否存在
     */
    public boolean fileExists(String fileKey) {
        try {
            HeadObjectRequest headRequest = HeadObjectRequest.builder()
                    .bucket(storageConfig.getBucket())
                    .key(fileKey)
                    .build();
            s3Client.headObject(headRequest);
            return true;
        } catch (NoSuchKeyException e) {
            return false;
        } catch (S3Exception e) {
            log.warn("检查文件存在性失败: {} - {}", fileKey, e.getMessage());
            return false;
        }
    }

    /**
     * 获取文件大小（字节）
     */
    public long getFileSize(String fileKey) {
        try {
            HeadObjectRequest headRequest = HeadObjectRequest.builder()
                    .bucket(storageConfig.getBucket())
                    .key(fileKey)
                    .build();
            return s3Client.headObject(headRequest).contentLength();
        } catch (S3Exception e) {
            log.error("获取文件大小失败: {} - {}", fileKey, e.getMessage());
            throw new BusinessException(ErrorCode.STORAGE_DOWNLOAD_FAILED, "获取文件信息失败");
        }
    }

    /**
     * 通用文件删除方法
     */
    private void deleteFile(String fileKey) {
        // 空键直接跳过
        if (fileKey == null || fileKey.isEmpty()) {
            log.debug("文件键为空，跳过删除");
            return;
        }

        // 检查文件是否存在，避免不必要的删除操作
        if (!fileExists(fileKey)) {
            log.warn("文件不存在，跳过删除: {}", fileKey);
            return;
        }

        try {
            DeleteObjectRequest deleteRequest = DeleteObjectRequest.builder()
                    .bucket(storageConfig.getBucket())
                    .key(fileKey)
                    .build();
            s3Client.deleteObject(deleteRequest);
            log.info("文件删除成功: {}", fileKey);
        } catch (S3Exception e) {
            log.error("删除文件失败: {} - {}", fileKey, e.getMessage(), e);
            throw new BusinessException(ErrorCode.STORAGE_DELETE_FAILED, "文件删除失败: " + e.getMessage());
        }
    }

    public String getFileUrl(String fileKey) {
        return String.format("%s/%s/%s", storageConfig.getEndpoint(), storageConfig.getBucket(), fileKey);
    }

    /**
     * 确保存储桶存在
     */
    public void ensureBucketExists() {
        try {
            HeadBucketRequest headRequest = HeadBucketRequest.builder()
                    .bucket(storageConfig.getBucket())
                    .build();
            s3Client.headBucket(headRequest);
            log.info("存储桶已存在: {}", storageConfig.getBucket());
        } catch (NoSuchBucketException e) {
            createBucket();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                createBucket();
                return;
            }
            log.error("检查存储桶失败: bucket={}, error={}", storageConfig.getBucket(), e.getMessage(), e);
            throw new BusinessException(
                    ErrorCode.STORAGE_UPLOAD_FAILED,
                    "检查存储桶失败: " + e.getMessage(),
                    e
            );
        }
    }

    private void createBucket() {
        try {
            log.info("存储桶不存在，正在创建: {}", storageConfig.getBucket());
            CreateBucketRequest createRequest = CreateBucketRequest.builder()
                    .bucket(storageConfig.getBucket())
                    .build();
            s3Client.createBucket(createRequest);
            log.info("存储桶创建成功: {}", storageConfig.getBucket());
        } catch (S3Exception e) {
            if (e.statusCode() == 409) {
                log.info("存储桶已由其他进程创建: {}", storageConfig.getBucket());
                return;
            }
            log.error("创建存储桶失败: bucket={}, error={}", storageConfig.getBucket(), e.getMessage(), e);
            throw new BusinessException(
                    ErrorCode.STORAGE_UPLOAD_FAILED,
                    "创建存储桶失败: " + e.getMessage(),
                    e
            );
        }
    }

    /**
     * 生成文件键
     */
    private String generateFileKey(String originalFilename, String prefix) {
        LocalDateTime now = LocalDateTime.now();
        String datePath = now.format(DATE_PATH_FORMAT);
        String uuid = UUID.randomUUID().toString();
        String safeName = sanitizeFilename(originalFilename);
        return String.format("%s/%s/%s_%s", prefix, datePath, uuid, safeName);
    }

    /**
     * 清理文件名，移除不安全的字符
     * <p>
     * 汉字转换为大驼峰拼音，保留字母、数字、点号、下划线和连字符，
     * 其他字符统一替换为下划线，防止 S3 存储出现问题。
     *
     * @param filename 原始文件名
     * @return 清理后的安全文件名
     */
    private String sanitizeFilename(String filename) {
        if (filename == null || filename.isEmpty()) {
            return "unknown";
        }
        return convertToPinyin(filename);
    }

    /**
     * 将字符串中的汉字转换为大驼峰拼音，非汉字字符保持不变
     *
     * @param input 输入字符串
     * @return 转换后的字符串
     */
    private String convertToPinyin(String input) {
        HanyuPinyinOutputFormat format = new HanyuPinyinOutputFormat();
        format.setCaseType(HanyuPinyinCaseType.LOWERCASE);
        format.setToneType(HanyuPinyinToneType.WITHOUT_TONE);

        StringBuilder result = new StringBuilder();
        for (char ch : input.toCharArray()) {
            try {
                String[] pinyins = PinyinHelper.toHanyuPinyinStringArray(ch, format);
                if (pinyins != null && pinyins.length > 0) {
                    // 首字母大写（大驼峰）
                    result.append(capitalize(pinyins[0]));
                } else {
                    // 非汉字字符直接保留，但特殊字符需要处理
                    result.append(sanitizeChar(ch));
                }
            } catch (BadHanyuPinyinOutputFormatCombination e) {
                result.append(sanitizeChar(ch));
            }
        }
        return result.toString();
    }

    /**
     * 处理单个字符，保留安全字符，其他替换为下划线
     */
    private char sanitizeChar(char ch) {
        if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) {
            return ch;
        }
        if (ch == '.' || ch == '_' || ch == '-') {
            return ch;
        }
        return '_';
    }

    /**
     * 首字母大写
     */
    private String capitalize(String str) {
        if (str == null || str.isEmpty()) {
            return str;
        }
        return str.substring(0, 1).toUpperCase() + str.substring(1);
    }
}
