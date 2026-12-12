package com.portfolio.analyzer.service;

import com.portfolio.analyzer.repository.IngestionJobRepository;
import com.portfolio.analyzer.security.TenantPrincipal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/**
 * 异步入库后台执行器。独立 Bean 确保 Spring @Async 代理生效。
 */
@Component
public class AsyncIngestionWorker {

    private static final Logger logger = LoggerFactory.getLogger(AsyncIngestionWorker.class);

    private final DocumentIngestionService ingestionService;
    private final IngestionJobRepository jobRepository;

    public AsyncIngestionWorker(DocumentIngestionService ingestionService, IngestionJobRepository jobRepository) {
        this.ingestionService = ingestionService;
        this.jobRepository = jobRepository;
    }

    @Async("ingestionExecutor")
    public void processAsync(
            TenantPrincipal principal,
            UUID jobId,
            DocumentExtractionService.PreparedFile preparedFile,
            String source) {
        long start = System.currentTimeMillis();
        try {
            jobRepository.markProcessing(principal, jobId);
            Map<String, Object> result = ingestionService.ingestPreparedBytes(
                    principal,
                    preparedFile.bytes(),
                    preparedFile.fileName(),
                    preparedFile.mimeType(),
                    preparedFile.fileSize(),
                    source
            );
            UUID documentId = UUID.fromString(String.valueOf(result.get("documentId")));
            int pages = ((Number) result.get("pagesProcessed")).intValue();
            int chunks = ((Number) result.get("chunksProcessed")).intValue();
            long elapsed = System.currentTimeMillis() - start;
            jobRepository.markCompleted(principal, jobId, documentId, pages, chunks, elapsed);
            logger.info("Async ingestion completed: jobId={}, documentId={}, elapsedMs={}", jobId, documentId, elapsed);
        } catch (Exception ex) {
            long elapsed = System.currentTimeMillis() - start;
            logger.error("Async ingestion failed: jobId={}, tenant={}, error={}",
                    jobId, principal.tenantId(), ex.getMessage(), ex);
            jobRepository.markFailed(principal, jobId, ex.getMessage(), elapsed);
        }
    }
}
