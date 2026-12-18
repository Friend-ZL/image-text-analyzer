package com.portfolio.analyzer.repository;

import com.portfolio.analyzer.dto.IngestionJobResponse;
import com.portfolio.analyzer.security.TenantPrincipal;
import com.portfolio.analyzer.security.TenantSession;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 异步入库任务持久化仓库（受 RLS + tenant_id + owner_user_id 双重隔离）。
 */
@Repository
public class IngestionJobRepository {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_PROCESSING = "PROCESSING";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_FAILED = "FAILED";

    private final JdbcTemplate jdbcTemplate;
    private final TenantSession tenantSession;

    public IngestionJobRepository(JdbcTemplate jdbcTemplate, TenantSession tenantSession) {
        this.jdbcTemplate = jdbcTemplate;
        this.tenantSession = tenantSession;
    }

    @Transactional
    public IngestionJobResponse createPending(
            TenantPrincipal principal,
            UUID jobId,
            String fileName,
            String contentType,
            long fileSize,
            String source) {
        tenantSession.apply(principal.tenantId());
        String[] groups = principal.groups().toArray(new String[0]);
        String sql = """
                INSERT INTO ingestion_job (
                    job_id, tenant_id, owner_user_id, acl_groups,
                    file_name, content_type, file_size, source, status
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        jdbcTemplate.update(sql,
                jobId,
                principal.tenantId(),
                principal.userId(),
                textArray(groups),
                fileName,
                contentType,
                fileSize,
                source,
                STATUS_PENDING);
        return findById(principal, jobId).orElseThrow();
    }

    @Transactional
    public void markProcessing(TenantPrincipal principal, UUID jobId) {
        tenantSession.apply(principal.tenantId());
        jdbcTemplate.update("""
                UPDATE ingestion_job
                SET status = ?, updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = ? AND job_id = ? AND owner_user_id = ?
                """, STATUS_PROCESSING, principal.tenantId(), jobId, principal.userId());
    }

    @Transactional
    public void markCompleted(
            TenantPrincipal principal,
            UUID jobId,
            UUID documentId,
            int pagesProcessed,
            int chunksProcessed,
            long processingTimeMs) {
        tenantSession.apply(principal.tenantId());
        jdbcTemplate.update("""
                UPDATE ingestion_job
                SET status = ?, document_id = ?, pages_processed = ?, chunks_processed = ?,
                    processing_time_ms = ?, error_message = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = ? AND job_id = ? AND owner_user_id = ?
                """,
                STATUS_COMPLETED,
                documentId,
                pagesProcessed,
                chunksProcessed,
                processingTimeMs,
                principal.tenantId(),
                jobId,
                principal.userId());
    }

    @Transactional
    public void markFailed(TenantPrincipal principal, UUID jobId, String errorMessage, long processingTimeMs) {
        tenantSession.apply(principal.tenantId());
        String safeMessage = errorMessage == null ? "入库处理失败" :
                (errorMessage.length() > 500 ? errorMessage.substring(0, 500) : errorMessage);
        jdbcTemplate.update("""
                UPDATE ingestion_job
                SET status = ?, error_message = ?, processing_time_ms = ?, updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = ? AND job_id = ? AND owner_user_id = ?
                """,
                STATUS_FAILED,
                safeMessage,
                processingTimeMs,
                principal.tenantId(),
                jobId,
                principal.userId());
    }

    @Transactional(readOnly = true)
    public Optional<IngestionJobResponse> findById(TenantPrincipal principal, UUID jobId) {
        tenantSession.apply(principal.tenantId());
        List<IngestionJobResponse> rows = jdbcTemplate.query("""
                SELECT job_id, document_id, file_name, content_type, file_size, source,
                       status, pages_processed, chunks_processed, processing_time_ms,
                       error_message, created_at, updated_at
                FROM ingestion_job
                WHERE tenant_id = ? AND job_id = ? AND owner_user_id = ?
                """, (rs, rowNum) -> mapRow(rs), principal.tenantId(), jobId, principal.userId());
        return rows.stream().findFirst();
    }

    @Transactional(readOnly = true)
    public List<IngestionJobResponse> listRecent(TenantPrincipal principal, int limit) {
        tenantSession.apply(principal.tenantId());
        return jdbcTemplate.query("""
                SELECT job_id, document_id, file_name, content_type, file_size, source,
                       status, pages_processed, chunks_processed, processing_time_ms,
                       error_message, created_at, updated_at
                FROM ingestion_job
                WHERE tenant_id = ? AND owner_user_id = ?
                ORDER BY created_at DESC
                LIMIT ?
                """, (rs, rowNum) -> mapRow(rs), principal.tenantId(), principal.userId(), limit);
    }

    private Array textArray(String[] values) {
        String[] safe = values == null ? new String[0] : values;
        return jdbcTemplate.execute((ConnectionCallback<Array>) connection ->
                connection.createArrayOf("text", safe));
    }

    private IngestionJobResponse mapRow(ResultSet rs) throws SQLException {
        String docId = rs.getString("document_id");
        Long fileSize = rs.getObject("file_size") != null ? rs.getLong("file_size") : null;
        Long procMs = rs.getObject("processing_time_ms") != null ? rs.getLong("processing_time_ms") : null;
        return new IngestionJobResponse(
                UUID.fromString(rs.getString("job_id")),
                docId != null ? UUID.fromString(docId) : null,
                rs.getString("file_name"),
                rs.getString("content_type"),
                fileSize,
                rs.getString("source"),
                rs.getString("status"),
                rs.getInt("pages_processed"),
                rs.getInt("chunks_processed"),
                procMs,
                rs.getString("error_message"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class)
        );
    }
}
