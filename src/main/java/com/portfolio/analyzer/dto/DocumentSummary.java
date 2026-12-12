package com.portfolio.analyzer.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 知识库文档摘要 DTO（仅包含租户/ACL允许可见的元数据）
 */
public record DocumentSummary(
        UUID documentId,
        String fileName,
        String contentType,
        Long fileSize,
        String source,
        Integer pageCount,
        Integer totalChunks,
        String embeddingModel,
        String ownerUserId,
        List<String> aclGroups,
        OffsetDateTime ingestedAt
) {
}
