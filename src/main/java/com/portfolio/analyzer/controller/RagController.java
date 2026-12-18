package com.portfolio.analyzer.controller;

import com.portfolio.analyzer.common.ApiResponse;
import com.portfolio.analyzer.common.ErrorCode;
import com.portfolio.analyzer.dto.ConversationMessageDto;
import com.portfolio.analyzer.dto.ConversationSummary;
import com.portfolio.analyzer.dto.DocumentSummary;
import com.portfolio.analyzer.dto.IngestionJobResponse;
import com.portfolio.analyzer.dto.RagQueryRequest;
import com.portfolio.analyzer.dto.RagQueryResponse;
import com.portfolio.analyzer.dto.UpdateAclRequest;
import com.portfolio.analyzer.exception.BusinessException;
import com.portfolio.analyzer.repository.ConversationRepository;
import com.portfolio.analyzer.security.TenantContext;
import com.portfolio.analyzer.security.TenantPrincipal;
import com.portfolio.analyzer.service.AsyncIngestionService;
import com.portfolio.analyzer.service.DocumentIngestionService;
import com.portfolio.analyzer.service.RagQueryService;
import jakarta.validation.Valid;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

/**
 * RAG 控制器 - 知识库入库、异步任务、文档管理、多轮会话与流式检索增强问答 API。
 */
@RestController
@RequestMapping("/api/v1/rag")
public class RagController {

    private final TenantContext tenantContext;
    private final DocumentIngestionService ingestionService;
    private final RagQueryService queryService;
    private final AsyncIngestionService asyncIngestionService;
    private final ConversationRepository conversationRepository;

    public RagController(
            TenantContext tenantContext,
            DocumentIngestionService ingestionService,
            RagQueryService queryService) {
        this(tenantContext, ingestionService, queryService, null, null);
    }

    @Autowired
    public RagController(
            TenantContext tenantContext,
            DocumentIngestionService ingestionService,
            RagQueryService queryService,
            ObjectProvider<AsyncIngestionService> asyncIngestionServiceProvider,
            ObjectProvider<ConversationRepository> conversationRepositoryProvider) {
        this.tenantContext = tenantContext;
        this.ingestionService = ingestionService;
        this.queryService = queryService;
        this.asyncIngestionService = asyncIngestionServiceProvider != null
                ? asyncIngestionServiceProvider.getIfAvailable()
                : null;
        this.conversationRepository = conversationRepositoryProvider != null
                ? conversationRepositoryProvider.getIfAvailable()
                : null;
    }

    /**
     * 同步入库文档
     */
    @PostMapping("/ingest")
    public ResponseEntity<ApiResponse<Map<String, Object>>> ingestDocument(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "source", required = false, defaultValue = "upload") String source) throws Exception {

        TenantPrincipal principal = tenantContext.current();
        Map<String, Object> result = ingestionService.ingestDocument(principal, file, source);
        return ResponseEntity.ok(ApiResponse.success(result));
    }

    /**
     * 异步入库文档（立即返回任务 ID，后台执行 VLM OCR + 批量 Embedding）
     */
    @PostMapping("/ingest/async")
    public ResponseEntity<ApiResponse<IngestionJobResponse>> ingestDocumentAsync(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "source", required = false, defaultValue = "upload") String source) throws Exception {
        if (asyncIngestionService == null) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "异步入库服务不可用");
        }
        TenantPrincipal principal = tenantContext.current();
        IngestionJobResponse job = asyncIngestionService.submit(principal, file, source);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.success(job));
    }

    /**
     * 查询单个异步入库任务状态
     */
    @GetMapping("/jobs/{jobId}")
    public ResponseEntity<ApiResponse<IngestionJobResponse>> getJob(@PathVariable String jobId) {
        if (asyncIngestionService == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "任务不存在");
        }
        TenantPrincipal principal = tenantContext.current();
        IngestionJobResponse job = asyncIngestionService.getJob(principal, jobId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "任务不存在"));
        return ResponseEntity.ok(ApiResponse.success(job));
    }

    /**
     * 查询当前用户最近的异步入库任务
     */
    @GetMapping("/jobs")
    public ResponseEntity<ApiResponse<List<IngestionJobResponse>>> listJobs() {
        TenantPrincipal principal = tenantContext.current();
        if (asyncIngestionService == null) {
            return ResponseEntity.ok(ApiResponse.success(List.of()));
        }
        return ResponseEntity.ok(ApiResponse.success(asyncIngestionService.listJobs(principal)));
    }

    /**
     * 查询当前租户/用户有权限查看的知识库文档列表
     */
    @GetMapping("/documents")
    public ResponseEntity<ApiResponse<List<DocumentSummary>>> listDocuments() {
        TenantPrincipal principal = tenantContext.current();
        return ResponseEntity.ok(ApiResponse.success(ingestionService.listDocuments(principal)));
    }

    /**
     * 删除本人拥有的文档及其向量块
     */
    @DeleteMapping("/documents/{documentId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> deleteDocument(@PathVariable String documentId) {
        TenantPrincipal principal = tenantContext.current();
        boolean deleted = ingestionService.deleteOwnedDocument(principal, documentId);
        if (!deleted) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "文档不存在");
        }
        return ResponseEntity.ok(ApiResponse.success(Map.of("documentId", documentId, "deleted", true)));
    }

    /**
     * 更新文档授权组 ACL（仅文档所有者可操作）
     */
    @PatchMapping("/documents/{documentId}/acl")
    public ResponseEntity<ApiResponse<Map<String, Object>>> updateDocumentAcl(
            @PathVariable String documentId,
            @Valid @RequestBody UpdateAclRequest request) {
        TenantPrincipal principal = tenantContext.current();
        boolean updated = ingestionService.updateOwnedDocumentAcl(principal, documentId, request.aclGroups());
        if (!updated) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "文档不存在");
        }
        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "documentId", documentId,
                "aclGroups", request.aclGroups()
        )));
    }

    /**
     * RAG 问答（支持可选 conversationId 进行多轮追问与自适应检索）
     */
    @PostMapping("/query")
    public ResponseEntity<ApiResponse<RagQueryResponse>> query(@Valid @RequestBody RagQueryRequest request) {
        TenantPrincipal principal = tenantContext.current();
        RagQueryResponse response;
        if (request.getConversationId() == null && request.isAdaptiveRetry()) {
            response = queryService.queryWithContext(principal, request.getQuestion());
        } else {
            response = queryService.queryWithContext(
                    principal, request.getQuestion(), request.getConversationId(), request.isAdaptiveRetry());
        }
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    /**
     * RAG SSE 流式问答
     */
    @PostMapping(value = "/query/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter queryStream(@Valid @RequestBody RagQueryRequest request) {
        TenantPrincipal principal = tenantContext.current();
        return queryService.streamQueryWithContext(
                principal, request.getQuestion(), request.getConversationId(), request.isAdaptiveRetry());
    }

    /**
     * 查询当前用户的多轮会话列表
     */
    @GetMapping("/conversations")
    public ResponseEntity<ApiResponse<List<ConversationSummary>>> listConversations() {
        TenantPrincipal principal = tenantContext.current();
        if (conversationRepository == null) {
            return ResponseEntity.ok(ApiResponse.success(List.of()));
        }
        return ResponseEntity.ok(ApiResponse.success(conversationRepository.listConversations(principal, 20)));
    }

    /**
     * 查询指定会话的消息历史
     */
    @GetMapping("/conversations/{conversationId}/messages")
    public ResponseEntity<ApiResponse<List<ConversationMessageDto>>> getConversationMessages(
            @PathVariable String conversationId) {
        TenantPrincipal principal = tenantContext.current();
        if (conversationRepository == null) {
            return ResponseEntity.ok(ApiResponse.success(List.of()));
        }
        return ResponseEntity.ok(ApiResponse.success(
                conversationRepository.getRecentMessages(principal, conversationId, 50)));
    }

    /**
     * 删除指定会话
     */
    @DeleteMapping("/conversations/{conversationId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> deleteConversation(@PathVariable String conversationId) {
        TenantPrincipal principal = tenantContext.current();
        if (conversationRepository == null || !conversationRepository.deleteConversation(principal, conversationId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "会话不存在");
        }
        return ResponseEntity.ok(ApiResponse.success(Map.of("conversationId", conversationId, "deleted", true)));
    }
}
