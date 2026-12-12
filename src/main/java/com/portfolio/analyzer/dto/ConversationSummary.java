package com.portfolio.analyzer.dto;

import java.time.OffsetDateTime;

/**
 * 多轮会话摘要 DTO
 */
public record ConversationSummary(
        String conversationId,
        String title,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {
}
