package com.portfolio.analyzer.service;

import com.portfolio.analyzer.common.ErrorCode;
import com.portfolio.analyzer.config.RagConfig;
import com.portfolio.analyzer.dto.DocumentChunk;
import com.portfolio.analyzer.dto.DocumentPage;
import com.portfolio.analyzer.dto.DocumentSummary;
import com.portfolio.analyzer.exception.BusinessException;
import com.portfolio.analyzer.repository.VectorStorePort;
import com.portfolio.analyzer.security.TenantPrincipal;
import com.portfolio.analyzer.security.TenantSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.sql.Array;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * 文档入库与知识库管理服务。
 *
 * <p>工程设计要点：
 * <ul>
 *   <li>文档提取（含 VLM OCR）与批量 Embedding 在数据库事务之外执行，避免长事务占用连接池</li>
 *   <li>仅在最后持久化 document/chunk 时开启短事务，并由 {@link TenantSession} 设置 app.tenant_id</li>
 *   <li>所有文档列表、删除、ACL 更新均在租户 + 所有者/ACL 边界内执行</li>
 * </ul>
 */
@Service
public class DocumentIngestionService {

    private static final Logger logger = LoggerFactory.getLogger(DocumentIngestionService.class);
    private static final int EMBEDDING_BATCH_SIZE = 10;

    private final VectorStorePort vectorStore;
    private final EmbeddingModel embeddingModel;
    private final RagConfig ragConfig;
    private final DocumentExtractionService extractionService;
    private final DocumentChunkingService chunkingService;
    private final JdbcTemplate jdbcTemplate;
    private final TenantSession tenantSession;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;

    /**
     * 供既有单元测试直接构造（无 TransactionManager 时直接执行）。
     */
    public DocumentIngestionService(
            VectorStorePort vectorStore,
            EmbeddingModel embeddingModel,
            RagConfig ragConfig,
            DocumentExtractionService extractionService,
            DocumentChunkingService chunkingService,
            JdbcTemplate jdbcTemplate,
            TenantSession tenantSession) {
        this(vectorStore, embeddingModel, ragConfig, extractionService,
                chunkingService, jdbcTemplate, tenantSession, null);
    }

    @Autowired
    public DocumentIngestionService(
            VectorStorePort vectorStore,
            EmbeddingModel embeddingModel,
            RagConfig ragConfig,
            DocumentExtractionService extractionService,
            DocumentChunkingService chunkingService,
            JdbcTemplate jdbcTemplate,
            TenantSession tenantSession,
            PlatformTransactionManager transactionManager) {
        this.vectorStore = vectorStore;
        this.embeddingModel = embeddingModel;
        this.ragConfig = ragConfig;
        this.extractionService = extractionService;
        this.chunkingService = chunkingService;
        this.jdbcTemplate = jdbcTemplate;
        this.tenantSession = tenantSession;
        if (transactionManager != null) {
            this.writeTx = new TransactionTemplate(transactionManager);
            this.readTx = new TransactionTemplate(transactionManager);
            this.readTx.setReadOnly(true);
            this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        } else {
            this.writeTx = null;
            this.readTx = null;
        }
    }

    /**
     * 同步入库文档（幂等操作）。
     * 提取、切块与批量向量化在事务外执行，最后通过短事务写库。
     */
    public Map<String, Object> ingestDocument(TenantPrincipal principal, MultipartFile file, String source)
            throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("文件不能为空");
        }

        String documentId = UUID.randomUUID().toString();
        logger.info("Starting document ingestion: documentId={}, file={}, source={}, tenant={}, user={}, fileSize={}",
                documentId, file.getOriginalFilename(), source, principal.tenantId(),
                principal.userId(), file.getSize());

        long startTime = System.currentTimeMillis();
        List<DocumentPage> pages = extractionService.extractPages(file);
        logger.info("Extracted {} pages from document {}", pages.size(), documentId);

        return finalizeIngestion(
                principal,
                documentId,
                pages,
                file.getOriginalFilename(),
                file.getContentType(),
                file.getSize(),
                source,
                startTime
        );
    }

    /**
     * 从已校验的字节数组入库（供异步任务调用）。
     */
    public Map<String, Object> ingestPreparedBytes(
            TenantPrincipal principal,
            byte[] fileBytes,
            String fileName,
            String mimeType,
            long fileSize,
            String source) throws IOException {
        String documentId = UUID.randomUUID().toString();
        logger.info("Starting async document ingestion: documentId={}, file={}, source={}, tenant={}, user={}, fileSize={}",
                documentId, fileName, source, principal.tenantId(), principal.userId(), fileSize);

        long startTime = System.currentTimeMillis();
        List<DocumentPage> pages = extractionService.extractPages(fileBytes, fileName, mimeType);
        logger.info("Extracted {} pages from document {}", pages.size(), documentId);

        return finalizeIngestion(principal, documentId, pages, fileName, mimeType, fileSize, source, startTime);
    }

    private Map<String, Object> finalizeIngestion(
            TenantPrincipal principal,
            String documentId,
            List<DocumentPage> pages,
            String fileName,
            String contentType,
            long fileSize,
            String source,
            long startTime) {
        List<DocumentChunk> chunks = chunkingService.chunkPages(pages);
        logger.info("Created {} chunks from document {}", chunks.size(), documentId);

        List<float[]> embeddings = embedChunksInBatches(chunks);
        List<VectorStorePort.ChunkData> chunkDataList = buildChunkDataList(
                documentId, chunks, embeddings, fileName, contentType, source);

        int affected = runInWriteTx(() -> {
            tenantSession.apply(principal.tenantId());
            saveDocumentMetadata(principal, documentId, fileName, contentType, fileSize,
                    source, pages.size(), chunks.size());
            return vectorStore.upsertChunks(principal, chunkDataList);
        });

        logger.info("Successfully upserted {} chunks for document {}", affected, documentId);

        long processingTime = System.currentTimeMillis() - startTime;
        Map<String, Object> result = new HashMap<>();
        result.put("documentId", documentId);
        result.put("pagesProcessed", pages.size());
        result.put("chunksProcessed", chunks.size());
        result.put("processingTimeMs", processingTime);
        return result;
    }

    private List<float[]> embedChunksInBatches(List<DocumentChunk> chunks) {
        if (chunks.isEmpty()) {
            return List.of();
        }
        List<float[]> allEmbeddings = new ArrayList<>(chunks.size());
        int expectedDim = ragConfig.getEmbeddingDimensions();

        for (int start = 0; start < chunks.size(); start += EMBEDDING_BATCH_SIZE) {
            int end = Math.min(start + EMBEDDING_BATCH_SIZE, chunks.size());
            List<String> batchTexts = new ArrayList<>(end - start);
            for (int i = start; i < end; i++) {
                batchTexts.add(chunks.get(i).getContent());
            }

            List<float[]> batchEmbeddings = embeddingModel.embed(batchTexts);
            if (batchEmbeddings == null || batchEmbeddings.size() != batchTexts.size()) {
                throw new IllegalStateException("Batch embedding size mismatch: expected "
                        + batchTexts.size() + ", got " + (batchEmbeddings == null ? 0 : batchEmbeddings.size()));
            }
            for (float[] embedding : batchEmbeddings) {
                if (embedding == null || embedding.length != expectedDim) {
                    throw new IllegalStateException("Embedding dimension mismatch: expected "
                            + expectedDim + ", got " + (embedding == null ? 0 : embedding.length));
                }
                allEmbeddings.add(embedding);
            }
        }
        return allEmbeddings;
    }

    private List<VectorStorePort.ChunkData> buildChunkDataList(
            String documentId,
            List<DocumentChunk> chunks,
            List<float[]> embeddings,
            String fileName,
            String contentType,
            String source) {
        List<VectorStorePort.ChunkData> chunkDataList = new ArrayList<>(chunks.size());
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("file_name", fileName);
        metadata.put("content_type", contentType);
        metadata.put("source", source);
        String metadataJson = toJsonString(metadata);

        UUID docUuid = UUID.fromString(documentId);
        for (int i = 0; i < chunks.size(); i++) {
            DocumentChunk chunk = chunks.get(i);
            chunkDataList.add(new VectorStorePort.ChunkData(
                    docUuid,
                    chunk.getPageNumber(),
                    i,
                    chunk.getSourceType().name().toLowerCase(),
                    chunk.getContent(),
                    ragConfig.getEmbeddingModel(),
                    ragConfig.getEmbeddingDimensions(),
                    embeddings.get(i),
                    metadataJson
            ));
        }
        return chunkDataList;
    }

    /**
     * 查询当前用户在租户内可访问的文档列表（owner 或 ACL 组交集）。
     */
    public List<DocumentSummary> listDocuments(TenantPrincipal principal) {
        return runInReadTx(() -> {
            tenantSession.apply(principal.tenantId());
            String sql = """
                    SELECT document_id, file_name, content_type, file_size, source,
                           page_count, total_chunks, embedding_model, owner_user_id,
                           acl_groups, ingested_at
                    FROM document
                    WHERE tenant_id = ?
                      AND (owner_user_id = ? OR acl_groups && ?::text[])
                    ORDER BY ingested_at DESC
                    """;
            String[] groupsArray = principal.groups().toArray(new String[0]);
            return jdbcTemplate.query(sql, (rs, rowNum) -> {
                Array aclSqlArray = rs.getArray("acl_groups");
                List<String> aclList = List.of();
                if (aclSqlArray != null) {
                    String[] arr = (String[]) aclSqlArray.getArray();
                    if (arr != null) {
                        aclList = List.of(arr);
                    }
                }
                return new DocumentSummary(
                        UUID.fromString(rs.getString("document_id")),
                        rs.getString("file_name"),
                        rs.getString("content_type"),
                        rs.getObject("file_size") != null ? rs.getLong("file_size") : null,
                        rs.getString("source"),
                        rs.getObject("page_count") != null ? rs.getInt("page_count") : null,
                        rs.getObject("total_chunks") != null ? rs.getInt("total_chunks") : null,
                        rs.getString("embedding_model"),
                        rs.getString("owner_user_id"),
                        aclList,
                        rs.getObject("ingested_at", OffsetDateTime.class)
                );
            }, principal.tenantId(), principal.userId(), textArray(groupsArray));
        });
    }

    /**
     * 仅文档所有者可删除文档；不存在或跨租户时返回 false（不泄露存在性）。
     */
    public boolean deleteOwnedDocument(TenantPrincipal principal, String documentId) {
        UUID docUuid = parseUuid(documentId);
        return runInWriteTx(() -> {
            tenantSession.apply(principal.tenantId());
            String owner = findDocumentOwner(principal.tenantId(), docUuid);
            if (owner == null) {
                return false;
            }
            if (!owner.equals(principal.userId())) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "仅文档所有者可删除文档");
            }
            vectorStore.deleteChunksByDocument(principal, docUuid);
            int deleted = jdbcTemplate.update(
                    "DELETE FROM document WHERE document_id = ? AND tenant_id = ? AND owner_user_id = ?",
                    docUuid, principal.tenantId(), principal.userId());
            if (deleted > 0) {
                logger.info("Deleted owned document: documentId={}, tenant={}, user={}",
                        documentId, principal.tenantId(), principal.userId());
            }
            return deleted > 0;
        });
    }

    /**
     * 仅文档所有者可更新文档 ACL 授权组。
     */
    public boolean updateOwnedDocumentAcl(TenantPrincipal principal, String documentId, Set<String> aclGroups) {
        UUID docUuid = parseUuid(documentId);
        return runInWriteTx(() -> {
            tenantSession.apply(principal.tenantId());
            String owner = findDocumentOwner(principal.tenantId(), docUuid);
            if (owner == null) {
                return false;
            }
            if (!owner.equals(principal.userId())) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "仅文档所有者可修改权限");
            }
            vectorStore.updateDocumentAcl(principal, docUuid, owner, aclGroups);
            return true;
        });
    }

    /**
     * 删除文档（保留既有多租户 0 行无异常契约）。
     */
    @Transactional
    public void deleteDocument(TenantPrincipal principal, String documentId) {
        tenantSession.apply(principal.tenantId());
        UUID docUuid = UUID.fromString(documentId);
        vectorStore.deleteChunksByDocument(principal, docUuid);

        String sql = "DELETE FROM document WHERE document_id = ? AND tenant_id = ?";
        int deleted = jdbcTemplate.update(sql, docUuid, principal.tenantId());

        if (deleted > 0) {
            logger.info("Deleted document: documentId={}, tenant={}", documentId, principal.tenantId());
        }
    }

    private String findDocumentOwner(String tenantId, UUID docUuid) {
        List<String> owners = jdbcTemplate.query(
                "SELECT owner_user_id FROM document WHERE document_id = ? AND tenant_id = ?",
                (rs, rowNum) -> rs.getString("owner_user_id"),
                docUuid, tenantId);
        return owners.isEmpty() ? null : owners.get(0);
    }

    private UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (Exception ex) {
            throw new IllegalArgumentException("无效的文档 ID");
        }
    }

    private <T> T runInWriteTx(java.util.function.Supplier<T> work) {
        if (writeTx != null) {
            return writeTx.execute(status -> work.get());
        }
        return work.get();
    }

    private <T> T runInReadTx(java.util.function.Supplier<T> work) {
        if (readTx != null) {
            return readTx.execute(status -> work.get());
        }
        return work.get();
    }

    private void saveDocumentMetadata(
            TenantPrincipal principal,
            String documentId,
            String fileName,
            String contentType,
            long fileSize,
            String source,
            int pageCount,
            int totalChunks) {

        String sql = "INSERT INTO document " +
                "(document_id, tenant_id, owner_user_id, acl_groups, file_name, content_type, " +
                "file_size, source, page_count, total_chunks, embedding_model, embedding_dim) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        Array groupsArray = textArray(principal.groups().toArray(new String[0]));

        jdbcTemplate.update(sql,
                UUID.fromString(documentId),
                principal.tenantId(),
                principal.userId(),
                groupsArray,
                fileName,
                contentType,
                fileSize,
                source,
                pageCount,
                totalChunks,
                ragConfig.getEmbeddingModel(),
                ragConfig.getEmbeddingDimensions()
        );

        logger.debug("Saved document metadata: documentId={}", documentId);
    }

    private Array textArray(String[] values) {
        String[] safe = values == null ? new String[0] : values;
        return jdbcTemplate.execute((ConnectionCallback<Array>) connection ->
                connection.createArrayOf("text", safe));
    }

    private String toJsonString(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return "{}";
        }

        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            sb.append("\"").append(entry.getKey()).append("\":");
            Object value = entry.getValue();
            if (value instanceof String) {
                sb.append("\"").append(escapeJson((String) value)).append("\"");
            } else {
                sb.append(value);
            }
        }
        sb.append("}");
        return sb.toString();
    }

    private String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
