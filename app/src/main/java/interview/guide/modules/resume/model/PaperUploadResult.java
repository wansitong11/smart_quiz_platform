package interview.guide.modules.resume.model;

import interview.guide.modules.practice.model.RecognitionStatus;

/**
 * 扫描件 / 多页图片上传结果。
 */
public record PaperUploadResult(
    Long paperId,
    int pageCount,
    RecognitionStatus recognitionStatus,
    ProcessingPath processingPath,
    boolean duplicate,
    String message
) {
}
