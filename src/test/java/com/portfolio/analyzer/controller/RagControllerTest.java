package com.portfolio.analyzer.controller;

import com.portfolio.analyzer.common.ErrorCode;
import com.portfolio.analyzer.dto.RagQueryResponse;
import com.portfolio.analyzer.security.TenantContext;
import com.portfolio.analyzer.security.TenantMissingException;
import com.portfolio.analyzer.security.TenantPrincipal;
import com.portfolio.analyzer.service.DocumentIngestionService;
import com.portfolio.analyzer.service.RagQueryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.security.oauth2.resource.servlet.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(
        controllers = RagController.class,
        excludeAutoConfiguration = {
                SecurityAutoConfiguration.class,
                SecurityFilterAutoConfiguration.class,
                UserDetailsServiceAutoConfiguration.class,
                OAuth2ResourceServerAutoConfiguration.class
        }
)
@ActiveProfiles("test")
class RagControllerTest {
    
    @Autowired
    private MockMvc mockMvc;
    
    @MockitoBean
    private TenantContext tenantContext;
    
    @MockitoBean
    private DocumentIngestionService ingestionService;
    
    @MockitoBean
    private RagQueryService queryService;

    @MockitoBean
    private com.portfolio.analyzer.service.AsyncIngestionService asyncIngestionService;

    @MockitoBean
    private com.portfolio.analyzer.repository.ConversationRepository conversationRepository;
    
    @Test
    void testIngestDocument_Success() throws Exception {
        TenantPrincipal principal = new TenantPrincipal("tenant-1", "user-1", Set.of(), Set.of());
        
        when(tenantContext.current()).thenReturn(principal);
        when(ingestionService.ingestDocument(any(TenantPrincipal.class), any(), anyString()))
                .thenReturn(Map.of(
                        "documentId", "doc-123",
                        "pagesProcessed", 5,
                        "chunksProcessed", 10,
                        "processingTimeMs", 1000L
                ));
        
        MockMultipartFile file = new MockMultipartFile(
                "file", "test.txt", "text/plain", "test content".getBytes()
        );
        
        mockMvc.perform(multipart("/api/v1/rag/ingest")
                        .file(file)
                        .param("source", "test-source")
                        .header("X-Tenant-Id", "tenant-1")
                        .header("X-User-Id", "user-1")
                        .header("X-Roles", "user")
                        .header("X-Groups", "group-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("00000"))
                .andExpect(jsonPath("$.data.documentId").value("doc-123"));
    }

    @Test
    void testIngestDocumentAsync_Returns202() throws Exception {
        TenantPrincipal principal = new TenantPrincipal("tenant-1", "user-1", Set.of(), Set.of());
        java.util.UUID jobId = java.util.UUID.randomUUID();
        var job = new com.portfolio.analyzer.dto.IngestionJobResponse(
                jobId, null, "test.pdf", "application/pdf", 128L, "upload",
                "PENDING", 0, 0, null, null, java.time.OffsetDateTime.now(), java.time.OffsetDateTime.now()
        );

        when(tenantContext.current()).thenReturn(principal);
        when(asyncIngestionService.submit(any(TenantPrincipal.class), any(), anyString())).thenReturn(job);

        MockMultipartFile file = new MockMultipartFile(
                "file", "test.pdf", "application/pdf", "%PDF-1.4".getBytes()
        );

        mockMvc.perform(multipart("/api/v1/rag/ingest/async")
                        .file(file)
                        .param("source", "upload"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value("00000"))
                .andExpect(jsonPath("$.data.jobId").value(jobId.toString()))
                .andExpect(jsonPath("$.data.status").value("PENDING"));
    }

    @Test
    void testListDocuments_Success() throws Exception {
        TenantPrincipal principal = new TenantPrincipal("tenant-1", "user-1", Set.of(), Set.of("g1"));
        java.util.UUID docId = java.util.UUID.randomUUID();
        var summary = new com.portfolio.analyzer.dto.DocumentSummary(
                docId, "spec.pdf", "application/pdf", 2048L, "upload",
                3, 5, "text-embedding-v4", "user-1", List.of("g1"), java.time.OffsetDateTime.now()
        );

        when(tenantContext.current()).thenReturn(principal);
        when(ingestionService.listDocuments(principal)).thenReturn(List.of(summary));

        mockMvc.perform(get("/api/v1/rag/documents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("00000"))
                .andExpect(jsonPath("$.data[0].documentId").value(docId.toString()))
                .andExpect(jsonPath("$.data[0].fileName").value("spec.pdf"));
    }

    @Test
    void testDeleteDocument_NotFoundReturns404() throws Exception {
        TenantPrincipal principal = new TenantPrincipal("tenant-1", "user-1", Set.of(), Set.of());
        when(tenantContext.current()).thenReturn(principal);
        when(ingestionService.deleteOwnedDocument(eq(principal), anyString())).thenReturn(false);

        mockMvc.perform(delete("/api/v1/rag/documents/" + java.util.UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("E40401"));
    }
    
    @Test
    void testIngestDocument_MissingTenant() throws Exception {
        when(tenantContext.current()).thenThrow(new TenantMissingException("Tenant ID required"));
        
        MockMultipartFile file = new MockMultipartFile(
                "file", "test.txt", "text/plain", "test".getBytes()
        );
        
        mockMvc.perform(multipart("/api/v1/rag/ingest")
                        .file(file))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ErrorCode.TENANT_MISSING.getCode()))
                .andExpect(jsonPath("$.code").value("E40102"));
    }
    
    @Test
    void testQuery_Success() throws Exception {
        TenantPrincipal principal = new TenantPrincipal("tenant-1", "user-1", Set.of(), Set.of());
        
        RagQueryResponse response = new RagQueryResponse(
                "Answer to the question",
                List.of(),
                "qwen-plus",
                500L
        );
        
        when(tenantContext.current()).thenReturn(principal);
        when(queryService.queryWithContext(any(TenantPrincipal.class), anyString()))
                .thenReturn(response);
        
        mockMvc.perform(post("/api/v1/rag/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Tenant-Id", "tenant-1")
                        .header("X-User-Id", "user-1")
                        .header("X-Roles", "user")
                        .header("X-Groups", "group-a")
                        .content("{\"question\": \"What is Spring AI?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("00000"))
                .andExpect(jsonPath("$.data.answer").value("Answer to the question"))
                .andExpect(jsonPath("$.data.model").value("qwen-plus"));
    }
    
    @Test
    void testQuery_MissingTenant() throws Exception {
        when(tenantContext.current()).thenThrow(new TenantMissingException("Missing X-Tenant-Id header"));
        
        mockMvc.perform(post("/api/v1/rag/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"test\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ErrorCode.TENANT_MISSING.getCode()))
                .andExpect(jsonPath("$.code").value("E40102"));
    }
    
    @Test
    void testQuery_InvalidQuestion() throws Exception {
        TenantPrincipal principal = new TenantPrincipal("tenant-1", "user-1", Set.of(), Set.of());
        
        when(tenantContext.current()).thenReturn(principal);
        when(queryService.queryWithContext(any(TenantPrincipal.class), anyString()))
                .thenThrow(new IllegalArgumentException("问题不能为空"));
        
        mockMvc.perform(post("/api/v1/rag/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Tenant-Id", "tenant-1")
                        .content("{\"question\": \"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("E40001"));
    }

    @Test
    void testQuery_QuestionTooLong_ShouldReturn400() throws Exception {
        String longQuestion = "a".repeat(2001);

        mockMvc.perform(post("/api/v1/rag/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Tenant-Id", "tenant-1")
                        .content("{\"question\": \"" + longQuestion + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("E40001"));
    }

    @Test
    void testQueryStream_QuestionTooLong_ShouldReturn400() throws Exception {
        String longQuestion = "a".repeat(2001);

        mockMvc.perform(post("/api/v1/rag/query/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Tenant-Id", "tenant-1")
                        .content("{\"question\": \"" + longQuestion + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("E40001"));
    }

    @Test
    void testIngestDocument_InvalidFileContent_ShouldReturn400() throws Exception {
        TenantPrincipal principal = new TenantPrincipal("tenant-1", "user-1", Set.of(), Set.of());
        when(tenantContext.current()).thenReturn(principal);
        when(ingestionService.ingestDocument(any(TenantPrincipal.class), any(), anyString()))
                .thenThrow(new com.portfolio.analyzer.exception.InvalidFileContentException("文件内容为空"));

        MockMultipartFile file = new MockMultipartFile(
                "file", "empty.txt", "text/plain", "   ".getBytes()
        );

        mockMvc.perform(multipart("/api/v1/rag/ingest")
                        .file(file))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("E40001"));
    }
}
