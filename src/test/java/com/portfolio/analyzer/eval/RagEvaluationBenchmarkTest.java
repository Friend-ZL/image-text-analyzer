package com.portfolio.analyzer.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.analyzer.ai.MultimodalAIClient;
import com.portfolio.analyzer.config.RagConfig;
import com.portfolio.analyzer.dto.RagQueryResponse;
import com.portfolio.analyzer.repository.VectorStorePort;
import com.portfolio.analyzer.rerank.DashScopeReranker;
import com.portfolio.analyzer.rerank.NoopReranker;
import com.portfolio.analyzer.security.TenantPrincipal;
import com.portfolio.analyzer.service.RagQueryService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.core.io.ClassPathResource;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 离线 RAG 评估基准：对比「纯向量召回」与「向量召回 + Rerank + minScore 截断」的 Top-1 命中率、MRR 与拒答率。
 */
class RagEvaluationBenchmarkTest {

    record EvalCandidate(String id, String content, int pageNo, double vectorDistance, double rerankScore) {}

    record EvalCase(
            String id,
            String category,
            String question,
            List<String> expectedKeywords,
            boolean expectAnswerable,
            List<EvalCandidate> candidates
    ) {}

    record EvalSummary(double top1HitRate, double mrr, double refusalAccuracy, double avgLatencyMs) {}

    @Test
    void rerankImprovesTop1HitRateAndRefusalAccuracyOverVectorOnly() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        List<EvalCase> cases = mapper.readValue(
                new ClassPathResource("eval/rag-eval-dataset.json").getInputStream(),
                new TypeReference<>() {}
        );

        EvalSummary vectorOnly = runEvaluation(cases, false, mapper);
        EvalSummary withRerank = runEvaluation(cases, true, mapper);

        System.out.printf(
                "%n=== RAG Offline Benchmark (%d cases) ===%n" +
                "| Strategy | Top-1 HitRate | MRR | Refusal Accuracy | Avg Latency |%n" +
                "| Vector-Only (TopK=3) | %.1f%% | %.3f | %.1f%% | %.1f ms |%n" +
                "| Vector + Rerank (minScore=0.3) | %.1f%% | %.3f | %.1f%% | %.1f ms |%n%n",
                cases.size(),
                vectorOnly.top1HitRate() * 100, vectorOnly.mrr(), vectorOnly.refusalAccuracy() * 100, vectorOnly.avgLatencyMs(),
                withRerank.top1HitRate() * 100, withRerank.mrr(), withRerank.refusalAccuracy() * 100, withRerank.avgLatencyMs()
        );

        assertThat(withRerank.top1HitRate()).isGreaterThan(vectorOnly.top1HitRate());
        assertThat(withRerank.mrr()).isGreaterThan(vectorOnly.mrr());
        assertThat(withRerank.refusalAccuracy()).isEqualTo(1.0);
    }

    private EvalSummary runEvaluation(List<EvalCase> cases, boolean enableRerank, ObjectMapper mapper) throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();

            RagConfig config = new RagConfig();
            config.setTopK(3);
            config.setRecallTopN(10);
            config.setSimilarityThreshold(0.6);
            config.setEmbeddingDimensions(1024);
            config.getRerank().setEnabled(enableRerank);
            config.getRerank().setMinScore(0.3);
            config.getRerank().setBaseUrl(server.url("/").toString());

            VectorStorePort vectorStore = mock(VectorStorePort.class);
            EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
            MultimodalAIClient aiClient = mock(MultimodalAIClient.class);

            when(embeddingModel.embed(anyString())).thenReturn(new float[1024]);
            when(aiClient.chat(anyString())).thenReturn("grounded-answer");

            DashScopeReranker reranker = new DashScopeReranker(config, mapper, "eval-dummy-key");
            RagQueryService service = new RagQueryService(
                    vectorStore, embeddingModel, aiClient, config,
                    new NoopReranker(), reranker, new SimpleMeterRegistry()
            );

            TenantPrincipal principal = new TenantPrincipal("eval-tenant", "eval-user", Set.of(), Set.of());

            int answerableCount = 0;
            int top1Hits = 0;
            double mrrSum = 0.0;
            int refusalTotal = 0;
            int refusalCorrect = 0;
            long totalMs = 0;

            for (EvalCase testCase : cases) {
                List<VectorStorePort.SearchResult> searchResults = testCase.candidates().stream()
                        .sorted(Comparator.comparingDouble(EvalCandidate::vectorDistance))
                        .limit(enableRerank ? config.getRecallTopN() : config.getTopK())
                        .map(c -> new VectorStorePort.SearchResult(
                                UUID.fromString(c.id()),
                                c.content(),
                                c.pageNo(),
                                "text",
                                c.vectorDistance(),
                                "{\"file_name\":\"eval.pdf\",\"source\":\"eval\"}"
                        ))
                        .toList();

                when(vectorStore.searchSimilar(any(TenantPrincipal.class), any(float[].class), anyInt(), anyDouble()))
                        .thenReturn(searchResults);

                if (enableRerank) {
                    List<EvalCandidate> orderedByVector = testCase.candidates().stream()
                            .sorted(Comparator.comparingDouble(EvalCandidate::vectorDistance))
                            .toList();
                    List<Map<String, Object>> rerankResults = new ArrayList<>();
                    List<Integer> indices = new ArrayList<>();
                    for (int i = 0; i < orderedByVector.size(); i++) {
                        indices.add(i);
                    }
                    indices.sort((a, b) -> Double.compare(
                            orderedByVector.get(b).rerankScore(),
                            orderedByVector.get(a).rerankScore()));
                    for (Integer idx : indices) {
                        rerankResults.add(Map.of(
                                "index", idx,
                                "relevance_score", orderedByVector.get(idx).rerankScore()
                        ));
                    }
                    String body = mapper.writeValueAsString(Map.of(
                            "request_id", "eval-" + testCase.id(),
                            "output", Map.of("results", rerankResults)
                    ));
                    server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(body));
                }

                long start = System.currentTimeMillis();
                RagQueryResponse response = service.queryWithContext(principal, testCase.question(), null, false);
                totalMs += (System.currentTimeMillis() - start);

                if (testCase.expectAnswerable()) {
                    answerableCount++;
                    List<RagQueryResponse.DocumentSource> sources = response.getSources();
                    if (!sources.isEmpty() && matchesAllKeywords(sources.get(0).getExcerpt(), testCase.expectedKeywords())) {
                        top1Hits++;
                    }
                    for (int rank = 0; rank < sources.size(); rank++) {
                        if (matchesAllKeywords(sources.get(rank).getExcerpt(), testCase.expectedKeywords())) {
                            mrrSum += 1.0 / (rank + 1);
                            break;
                        }
                    }
                } else {
                    refusalTotal++;
                    if (response.getSources().isEmpty() && response.getAnswer().contains("没有找到相关信息")) {
                        refusalCorrect++;
                    }
                }
            }

            return new EvalSummary(
                    answerableCount == 0 ? 0.0 : (double) top1Hits / answerableCount,
                    answerableCount == 0 ? 0.0 : mrrSum / answerableCount,
                    refusalTotal == 0 ? 1.0 : (double) refusalCorrect / refusalTotal,
                    cases.isEmpty() ? 0.0 : (double) totalMs / cases.size()
            );
        }
    }

    private static boolean matchesAllKeywords(String text, List<String> keywords) {
        if (text == null) return false;
        for (String kw : keywords) {
            if (!text.contains(kw)) {
                return false;
            }
        }
        return true;
    }
}
