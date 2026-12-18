package com.portfolio.analyzer.controller;

import com.portfolio.analyzer.common.ApiResponse;
import com.portfolio.analyzer.dto.RagQueryRequest;
import com.portfolio.analyzer.dto.RagQueryResponse;
import com.portfolio.analyzer.security.TenantContext;
import com.portfolio.analyzer.security.TenantPrincipal;
import com.portfolio.analyzer.service.DocumentIngestionService;
import com.portfolio.analyzer.service.RagQueryService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

/**
 * RAG控制器 - Stage 2
 * 
 * <p>提供文档入库和RAG查询的HTTP API。
 * 使用BE-1的/api/v1路由版本和统一响应体。
 * 
 * @since Stage 2 - VectorStore port refactor
 */
@RestController
@RequestMapping("/api/v1/rag")
public class RagController {
    
    private final TenantContext tenantContext;
    private final DocumentIngestionService ingestionService;
    private final RagQueryService queryService;
    
    public RagController(
            TenantContext tenantContext,
            DocumentIngestionService ingestionService,
            RagQueryService queryService) {
        this.tenantContext = tenantContext;
        this.ingestionService = ingestionService;
        this.queryService = queryService;
    }
    
    /**
     * 入库文档
     * 
     * @param file 上传的文件
     * @param source 文档来源（可选）
     * @return 入库结果（使用BE-1统一响应体）
     */
    @PostMapping("/ingest")
    public ResponseEntity<ApiResponse<Map<String, Object>>> ingestDocument(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "source", required = false, defaultValue = "upload") String source) throws Exception {
        
        // 在entry层解析TenantPrincipal一次
        TenantPrincipal principal = tenantContext.current();
        
        Map<String, Object> result = ingestionService.ingestDocument(principal, file, source);
        return ResponseEntity.ok(ApiResponse.success(result));
    }
    
    /**
     * RAG查询
     * 
     * @param request 查询请求（包含问题）
     * @return 查询响应（包含答案和来源，使用BE-1统一响应体）
     */
    @PostMapping("/query")
    public ResponseEntity<ApiResponse<RagQueryResponse>> query(@Valid @RequestBody RagQueryRequest request) {
        // 在entry层解析TenantPrincipal一次
        TenantPrincipal principal = tenantContext.current();
        
        RagQueryResponse response = queryService.queryWithContext(principal, request.getQuestion());
        return ResponseEntity.ok(ApiResponse.success(response));
    }
}
