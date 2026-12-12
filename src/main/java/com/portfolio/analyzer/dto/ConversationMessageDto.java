package com.portfolio.analyzer.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 多轮会话消息 DTO
 */
public record ConversationMessageDto(
        UUID id,
        String role,
        String content,
        List<RagQueryResponse.DocumentSource> sources,
        List<RagQueryResponse.AgentStep> steps,
        OffsetDateTime createdAt
) {
}
