package com.portfolio.analyzer.repository;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.analyzer.common.ErrorCode;
import com.portfolio.analyzer.dto.ConversationMessageDto;
import com.portfolio.analyzer.dto.ConversationSummary;
import com.portfolio.analyzer.dto.RagQueryResponse;
import com.portfolio.analyzer.exception.BusinessException;
import com.portfolio.analyzer.security.TenantPrincipal;
import com.portfolio.analyzer.security.TenantSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 多轮会话持久化仓库（受 Postgres FORCE RLS + tenant_id + owner_user_id 隔离）。
 */
@Repository
public class ConversationRepository {

    private static final Logger logger = LoggerFactory.getLogger(ConversationRepository.class);

    private final JdbcTemplate jdbcTemplate;
    private final TenantSession tenantSession;
    private final ObjectMapper objectMapper;

    public ConversationRepository(
            JdbcTemplate jdbcTemplate,
            TenantSession tenantSession,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.tenantSession = tenantSession;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public void ensureOwnedConversation(TenantPrincipal principal, String conversationId, String titleHint) {
        tenantSession.apply(principal.tenantId());
        List<String> owners = jdbcTemplate.query(
                "SELECT owner_user_id FROM conversation WHERE tenant_id = ? AND conversation_id = ?",
                (rs, rowNum) -> rs.getString("owner_user_id"),
                principal.tenantId(), conversationId
        );
        if (!owners.isEmpty()) {
            if (!owners.get(0).equals(principal.userId())) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "无权限访问该会话");
            }
            return;
        }

        String title = deriveTitle(titleHint);
        jdbcTemplate.update("""
                INSERT INTO conversation (tenant_id, conversation_id, owner_user_id, title)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (tenant_id, conversation_id) DO NOTHING
                """, principal.tenantId(), conversationId, principal.userId(), title);
    }

    @Transactional(readOnly = true)
    public List<ConversationMessageDto> getRecentMessages(TenantPrincipal principal, String conversationId, int limit) {
        tenantSession.apply(principal.tenantId());
        List<String> owners = jdbcTemplate.query(
                "SELECT owner_user_id FROM conversation WHERE tenant_id = ? AND conversation_id = ?",
                (rs, rowNum) -> rs.getString("owner_user_id"),
                principal.tenantId(), conversationId
        );
        if (owners.isEmpty()) {
            return List.of();
        }
        if (!owners.get(0).equals(principal.userId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权限访问该会话");
        }

        List<ConversationMessageDto> desc = jdbcTemplate.query("""
                SELECT id, role, content, sources_json, steps_json, created_at
                FROM conversation_message
                WHERE tenant_id = ? AND conversation_id = ? AND owner_user_id = ?
                ORDER BY created_at DESC
                LIMIT ?
                """, (rs, rowNum) -> mapMessage(rs), principal.tenantId(), conversationId, principal.userId(), limit);

        java.util.Collections.reverse(desc);
        return desc;
    }

    @Transactional
    public void appendTurn(
            TenantPrincipal principal,
            String conversationId,
            String userQuestion,
            String assistantAnswer,
            List<RagQueryResponse.DocumentSource> sources,
            List<RagQueryResponse.AgentStep> steps) {
        ensureOwnedConversation(principal, conversationId, userQuestion);

        String sourcesJson = serializeJson(sources == null ? List.of() : sources);
        String stepsJson = serializeJson(steps == null ? List.of() : steps);

        jdbcTemplate.update("""
                INSERT INTO conversation_message (tenant_id, conversation_id, owner_user_id, role, content)
                VALUES (?, ?, ?, 'USER', ?)
                """, principal.tenantId(), conversationId, principal.userId(), userQuestion);

        jdbcTemplate.update("""
                INSERT INTO conversation_message (
                    tenant_id, conversation_id, owner_user_id, role, content, sources_json, steps_json
                ) VALUES (?, ?, ?, 'ASSISTANT', ?, ?::jsonb, ?::jsonb)
                """, principal.tenantId(), conversationId, principal.userId(), assistantAnswer, sourcesJson, stepsJson);

        jdbcTemplate.update("""
                UPDATE conversation SET updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = ? AND conversation_id = ? AND owner_user_id = ?
                """, principal.tenantId(), conversationId, principal.userId());
    }

    @Transactional(readOnly = true)
    public List<ConversationSummary> listConversations(TenantPrincipal principal, int limit) {
        tenantSession.apply(principal.tenantId());
        return jdbcTemplate.query("""
                SELECT conversation_id, title, created_at, updated_at
                FROM conversation
                WHERE tenant_id = ? AND owner_user_id = ?
                ORDER BY updated_at DESC
                LIMIT ?
                """, (rs, rowNum) -> new ConversationSummary(
                rs.getString("conversation_id"),
                rs.getString("title"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class)
        ), principal.tenantId(), principal.userId(), limit);
    }

    @Transactional
    public boolean deleteConversation(TenantPrincipal principal, String conversationId) {
        tenantSession.apply(principal.tenantId());
        int deleted = jdbcTemplate.update("""
                DELETE FROM conversation
                WHERE tenant_id = ? AND conversation_id = ? AND owner_user_id = ?
                """, principal.tenantId(), conversationId, principal.userId());
        return deleted > 0;
    }

    private ConversationMessageDto mapMessage(ResultSet rs) throws SQLException {
        List<RagQueryResponse.DocumentSource> sources = parseJson(
                rs.getString("sources_json"),
                new TypeReference<List<RagQueryResponse.DocumentSource>>() {}
        );
        List<RagQueryResponse.AgentStep> steps = parseJson(
                rs.getString("steps_json"),
                new TypeReference<List<RagQueryResponse.AgentStep>>() {}
        );
        return new ConversationMessageDto(
                UUID.fromString(rs.getString("id")),
                rs.getString("role"),
                rs.getString("content"),
                sources,
                steps,
                rs.getObject("created_at", OffsetDateTime.class)
        );
    }

    private String serializeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            logger.warn("Failed to serialize conversation metadata: {}", e.getMessage());
            return "[]";
        }
    }

    private <T> List<T> parseJson(String raw, TypeReference<List<T>> typeRef) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(raw, typeRef);
        } catch (Exception e) {
            logger.warn("Failed to parse conversation metadata JSON: {}", e.getMessage());
            return List.of();
        }
    }

    private String deriveTitle(String titleHint) {
        if (titleHint == null || titleHint.isBlank()) {
            return "新对话";
        }
        String trimmed = titleHint.trim().replaceAll("\\s+", " ");
        return trimmed.length() > 60 ? trimmed.substring(0, 60) + "..." : trimmed;
    }
}
