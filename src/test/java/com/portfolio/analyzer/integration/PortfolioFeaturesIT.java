package com.portfolio.analyzer.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.analyzer.security.TestJwtSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 端到端集成测试：V4 异步入库、文档列表/ACL/删除、多轮会话与 SSE 流式输出（共享 pgvector 容器）。
 */
class PortfolioFeaturesIT extends AbstractPgVectorIT {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void asyncIngestListAclDeleteAndMultiTurnStreamWorkWithTenantIsolation() throws Exception {
        String aliceToken = TestJwtSupport.token("alice", "tenant-v4-a", List.of("finance"));
        String bobToken = TestJwtSupport.token("bob", "tenant-v4-a", List.of("eng"));
        String carolToken = TestJwtSupport.token("carol", "tenant-v4-b", List.of("finance"));

        // 1. Alice submits async ingestion
        ResponseEntity<String> asyncResp = postAsyncIngest(
                aliceToken,
                "Q4 Budget Report: Cloud infrastructure spend is 120,000 USD.".getBytes(StandardCharsets.UTF_8),
                "budget-q4.txt"
        );
        assertThat(asyncResp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode jobData = objectMapper.readTree(asyncResp.getBody()).path("data");
        String jobId = jobData.get("jobId").asText();
        assertThat(jobId).isNotBlank();

        // 2. Poll job until COMPLETED
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(150)).untilAsserted(() -> {
            ResponseEntity<String> poll = getWithToken(aliceToken, "/api/v1/rag/jobs/" + jobId);
            assertThat(poll.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode pollData = objectMapper.readTree(poll.getBody()).path("data");
            assertThat(pollData.get("status").asText()).isEqualTo("COMPLETED");
            assertThat(pollData.get("documentId").asText()).isNotBlank();
            assertThat(pollData.get("chunksProcessed").asInt()).isPositive();
        });

        // 3. Carol (different tenant) cannot see Alice's job or documents
        ResponseEntity<String> carolJob = getWithToken(carolToken, "/api/v1/rag/jobs/" + jobId);
        assertThat(carolJob.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<String> carolDocs = getWithToken(carolToken, "/api/v1/rag/documents");
        assertThat(objectMapper.readTree(carolDocs.getBody()).path("data")).isEmpty();

        // 4. Bob (same tenant, different group) cannot see Alice's finance doc until ACL updated
        ResponseEntity<String> bobDocsBefore = getWithToken(bobToken, "/api/v1/rag/documents");
        assertThat(objectMapper.readTree(bobDocsBefore.getBody()).path("data")).isEmpty();

        ResponseEntity<String> aliceDocs = getWithToken(aliceToken, "/api/v1/rag/documents");
        JsonNode aliceDocsArr = objectMapper.readTree(aliceDocs.getBody()).path("data");
        assertThat(aliceDocsArr).hasSize(1);
        String docId = aliceDocsArr.get(0).get("documentId").asText();

        // Alice shares doc with "eng" group
        HttpHeaders patchHeaders = new HttpHeaders();
        patchHeaders.setContentType(MediaType.APPLICATION_JSON);
        patchHeaders.setBearerAuth(aliceToken);
        ResponseEntity<String> aclResp = restTemplate.exchange(
                "/api/v1/rag/documents/" + docId + "/acl",
                HttpMethod.PATCH,
                new HttpEntity<>(Map.of("aclGroups", List.of("finance", "eng")), patchHeaders),
                String.class
        );
        assertThat(aclResp.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> bobDocsAfter = getWithToken(bobToken, "/api/v1/rag/documents");
        assertThat(objectMapper.readTree(bobDocsAfter.getBody()).path("data")).hasSize(1);

        // Bob cannot delete Alice's document (403)
        ResponseEntity<String> bobDelete = deleteWithToken(bobToken, "/api/v1/rag/documents/" + docId);
        assertThat(bobDelete.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 5. Alice runs streaming RAG query with conversationId
        String convId = "conv-" + UUID.randomUUID();
        HttpHeaders sseHeaders = new HttpHeaders();
        sseHeaders.setContentType(MediaType.APPLICATION_JSON);
        sseHeaders.setAccept(List.of(MediaType.TEXT_EVENT_STREAM));
        sseHeaders.setBearerAuth(aliceToken);
        String streamReq = objectMapper.writeValueAsString(Map.of(
                "question", "Cloud spend?",
                "conversationId", convId
        ));
        ResponseEntity<String> sseResp = restTemplate.postForEntity(
                "/api/v1/rag/query/stream",
                new HttpEntity<>(streamReq, sseHeaders),
                String.class
        );
        assertThat(sseResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sseResp.getBody()).contains("event:metadata");
        assertThat(sseResp.getBody()).contains("event:token");
        assertThat(sseResp.getBody()).contains("event:done");

        // 6. Conversation history is persisted for Alice and isolated from Bob/Carol
        ResponseEntity<String> aliceMsgs = getWithToken(aliceToken, "/api/v1/rag/conversations/" + convId + "/messages");
        assertThat(aliceMsgs.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(objectMapper.readTree(aliceMsgs.getBody()).path("data")).hasSize(2);

        ResponseEntity<String> bobMsgs = getWithToken(bobToken, "/api/v1/rag/conversations/" + convId + "/messages");
        assertThat(bobMsgs.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<String> carolMsgs = getWithToken(carolToken, "/api/v1/rag/conversations/" + convId + "/messages");
        assertThat(objectMapper.readTree(carolMsgs.getBody()).path("data")).isEmpty();

        // 7. Alice deletes her document
        ResponseEntity<String> aliceDelete = deleteWithToken(aliceToken, "/api/v1/rag/documents/" + docId);
        assertThat(aliceDelete.getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> aliceDocsAfterDelete = getWithToken(aliceToken, "/api/v1/rag/documents");
        assertThat(objectMapper.readTree(aliceDocsAfterDelete.getBody()).path("data")).isEmpty();

        // 8. Verify V4 FORCE RLS is active on new tables
        List<Map<String, Object>> rlsFlags = inTenant("tenant-v4-a", () -> jdbcTemplate.queryForList(
                "SELECT relname, relrowsecurity, relforcerowsecurity FROM pg_class " +
                        "WHERE relname IN ('ingestion_job', 'conversation', 'conversation_message') ORDER BY relname"
        ));
        assertThat(rlsFlags).hasSize(3);
        assertThat(rlsFlags).allSatisfy(row -> {
            assertThat(row.get("relrowsecurity")).isEqualTo(true);
            assertThat(row.get("relforcerowsecurity")).isEqualTo(true);
        });
    }

    private ResponseEntity<String> postAsyncIngest(String token, byte[] bytes, String filename) {
        HttpHeaders fileHeaders = new HttpHeaders();
        fileHeaders.setContentType(MediaType.TEXT_PLAIN);
        fileHeaders.setContentDispositionFormData("file", filename);
        ByteArrayResource resource = new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return filename;
            }
        };
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", new HttpEntity<>(resource, fileHeaders));
        body.add("source", "it-async");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        headers.setBearerAuth(token);
        return restTemplate.postForEntity("/api/v1/rag/ingest/async", new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> getWithToken(String token, String url) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private ResponseEntity<String> deleteWithToken(String token, String url) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return restTemplate.exchange(url, HttpMethod.DELETE, new HttpEntity<>(headers), String.class);
    }
}
