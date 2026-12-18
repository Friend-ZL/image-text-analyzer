package com.portfolio.analyzer.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 异步入库任务状态 DTO
 */
public record IngestionJobResponse(
        UUID jobId,
        UUID documentId,
        String fileName,
        String contentType,
        Long fileSize,
        String source,
        String status,
        int pagesProcessed,
        int chunksProcessed,
        Long processingTimeMs,
        String errorMessage,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {
}
