package com.portfolio.analyzer.service;

import com.portfolio.analyzer.dto.IngestionJobResponse;
import com.portfolio.analyzer.repository.IngestionJobRepository;
import com.portfolio.analyzer.security.TenantPrincipal;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 异步入库任务协调服务。
 */
@Service
public class AsyncIngestionService {

    private final DocumentExtractionService extractionService;
    private final IngestionJobRepository jobRepository;
    private final AsyncIngestionWorker worker;

    public AsyncIngestionService(
            DocumentExtractionService extractionService,
            IngestionJobRepository jobRepository,
            AsyncIngestionWorker worker) {
        this.extractionService = extractionService;
        this.jobRepository = jobRepository;
        this.worker = worker;
    }

    public IngestionJobResponse submit(TenantPrincipal principal, MultipartFile file, String source) throws IOException {
        DocumentExtractionService.PreparedFile prepared = extractionService.validateAndDetect(file);
        UUID jobId = UUID.randomUUID();
        IngestionJobResponse job = jobRepository.createPending(
                principal,
                jobId,
                prepared.fileName(),
                prepared.mimeType(),
                prepared.fileSize(),
                source
        );
        worker.processAsync(principal, jobId, prepared, source);
        return job;
    }

    public Optional<IngestionJobResponse> getJob(TenantPrincipal principal, String jobId) {
        UUID uuid;
        try {
            uuid = UUID.fromString(jobId);
        } catch (Exception ex) {
            throw new IllegalArgumentException("无效的任务 ID");
        }
        return jobRepository.findById(principal, uuid);
    }

    public List<IngestionJobResponse> listJobs(TenantPrincipal principal) {
        return jobRepository.listRecent(principal, 20);
    }
}
