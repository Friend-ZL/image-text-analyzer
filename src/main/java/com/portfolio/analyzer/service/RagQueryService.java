package com.portfolio.analyzer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.analyzer.ai.MultimodalAIClient;
import com.portfolio.analyzer.config.RagConfig;
import com.portfolio.analyzer.dto.ConversationMessageDto;
import com.portfolio.analyzer.dto.RagQueryResponse;
import com.portfolio.analyzer.repository.ConversationRepository;
import com.portfolio.analyzer.repository.VectorStorePort;
import com.portfolio.analyzer.rerank.DashScopeReranker;
import com.portfolio.analyzer.rerank.NoopReranker;
import com.portfolio.analyzer.rerank.RerankFailedException;
import com.portfolio.analyzer.rerank.RerankerPort;
import com.portfolio.analyzer.security.TenantPrincipal;
import com.portfolio.analyzer.util.PromptInjectionSanitizer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * RAG 查询服务（支持多租户隔离、Rerank 降级、多轮对话记忆、自适应检索改写与 SSE 流式输出）。
 *
 * <p>租户/ACL 过滤在数据库 SQL WHERE 子句中执行，发生在 LIMIT 之前；
 * 重排只处理已经过滤后的候选；多轮会话历史同样受 Postgres FORCE RLS 保护。
 */
@Service
public class RagQueryService {

    private static final Logger logger = LoggerFactory.getLogger(RagQueryService.class);
    private static final int HISTORY_LIMIT = 6;
    private static final long SSE_TIMEOUT_MS = 120_000L;
    private static final String EMPTY_ANSWER = "抱歉，我在知识库中没有找到相关信息来回答您的问题。";

    private final VectorStorePort vectorStore;
    private final EmbeddingModel embeddingModel;
    private final MultimodalAIClient aiClient;
    private final RagConfig ragConfig;
    private final NoopReranker noopReranker;
    private final DashScopeReranker dashScopeReranker;
    private final Counter fallbackCounter;
    private final ConversationRepository conversationRepository;
    private final ObjectMapper objectMapper;
    private final Executor streamExecutor;

    /**
     * 供未接入重排的调用方和既有单测使用。重排视为关闭。
     */
    public RagQueryService(
            VectorStorePort vectorStore,
            EmbeddingModel embeddingModel,
            MultimodalAIClient aiClient,
            RagConfig ragConfig) {
        this(vectorStore, embeddingModel, aiClient, ragConfig,
                new NoopReranker(), null, new SimpleMeterRegistry());
    }

    public RagQueryService(
            VectorStorePort vectorStore,
            EmbeddingModel embeddingModel,
            MultimodalAIClient aiClient,
            RagConfig ragConfig,
            NoopReranker noopReranker,
            DashScopeReranker dashScopeReranker,
            MeterRegistry meterRegistry) {
        this(vectorStore, embeddingModel, aiClient, ragConfig,
                noopReranker, dashScopeReranker, meterRegistry, null, null, null);
    }

    @Autowired
    public RagQueryService(
            VectorStorePort vectorStore,
            EmbeddingModel embeddingModel,
            MultimodalAIClient aiClient,
            RagConfig ragConfig,
            NoopReranker noopReranker,
            DashScopeReranker dashScopeReranker,
            MeterRegistry meterRegistry,
            ObjectProvider<ConversationRepository> conversationRepositoryProvider,
            ObjectProvider<ObjectMapper> objectMapperProvider,
            @Qualifier("ingestionExecutor") ObjectProvider<Executor> executorProvider) {
        this.vectorStore = vectorStore;
        this.embeddingModel = embeddingModel;
        this.aiClient = aiClient;
        this.ragConfig = ragConfig;
        this.noopReranker = noopReranker;
        this.dashScopeReranker = dashScopeReranker;
        MeterRegistry registry = meterRegistry == null ? new SimpleMeterRegistry() : meterRegistry;
        this.fallbackCounter = Counter.builder("rag.rerank.fallback")
                .description("RAG rerank calls that fell back to vector similarity order")
                .register(registry);
        this.conversationRepository = conversationRepositoryProvider != null
                ? conversationRepositoryProvider.getIfAvailable()
                : null;
        this.objectMapper = objectMapperProvider != null
                ? objectMapperProvider.getIfAvailable(ObjectMapper::new)
                : new ObjectMapper();
        this.streamExecutor = executorProvider != null
                ? executorProvider.getIfAvailable()
                : null;
    }

    /**
     * 单轮兼容入口
     */
    public RagQueryResponse queryWithContext(TenantPrincipal principal, String question) {
        return queryWithContext(principal, question, null, true);
    }

    /**
     * 完整 RAG / Agent 问答（支持多轮对话与自适应检索重试）
     */
    public RagQueryResponse queryWithContext(
            TenantPrincipal principal,
            String question,
            String conversationId,
            boolean adaptiveRetry) {
        ExecutionPlan plan = prepareExecution(principal, question, conversationId, adaptiveRetry);

        if (!plan.hasEvidence()) {
            long latencyMs = System.currentTimeMillis() - plan.startTime();
            persistConversationIfNeeded(principal, plan.conversationId(), question, EMPTY_ANSWER, List.of(), plan.steps());
            return new RagQueryResponse(
                    EMPTY_ANSWER,
                    List.of(),
                    ragConfig.getChatModel(),
                    latencyMs,
                    plan.reranked(),
                    plan.conversationId(),
                    plan.rewrittenQuery(),
                    plan.steps()
            );
        }

        long genStart = System.currentTimeMillis();
        logger.debug("Calling LLM with prompt length: {}", plan.prompt().length());
        String answer = aiClient.chat(plan.prompt());
        long genMs = System.currentTimeMillis() - genStart;

        List<RagQueryResponse.AgentStep> allSteps = new ArrayList<>(plan.steps());
        allSteps.add(new RagQueryResponse.AgentStep("generate", "基于检索证据生成回答", genMs));

        persistConversationIfNeeded(principal, plan.conversationId(), question, answer, plan.sources(), allSteps);

        long latencyMs = System.currentTimeMillis() - plan.startTime();
        logger.info("RAG query completed in {}ms with {} sources, reranked={}, conversationId={}",
                latencyMs, plan.sources().size(), plan.reranked(), plan.conversationId());

        return new RagQueryResponse(
                answer,
                plan.sources(),
                ragConfig.getChatModel(),
                latencyMs,
                plan.reranked(),
                plan.conversationId(),
                plan.rewrittenQuery(),
                allSteps
        );
    }

    /**
     * SSE 流式 RAG / Agent 问答。
     * 先推送 metadata 事件（命中来源 + Agent 轨迹），再逐 token 推送，最后持久化对话并发送 done 事件。
     */
    public SseEmitter streamQueryWithContext(
            TenantPrincipal principal,
            String question,
            String conversationId,
            boolean adaptiveRetry) {
        if (question == null || question.trim().isEmpty()) {
            throw new IllegalArgumentException("问题不能为空");
        }

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(() -> {
            closed.set(true);
            emitter.complete();
        });
        emitter.onError(ex -> closed.set(true));

        Runnable task = () -> executeStream(principal, question, conversationId, adaptiveRetry, emitter, closed);
        if (streamExecutor != null) {
            streamExecutor.execute(task);
        } else {
            Thread worker = new Thread(task, "rag-sse-stream");
            worker.setDaemon(true);
            worker.start();
        }
        return emitter;
    }

    private void executeStream(
            TenantPrincipal principal,
            String question,
            String conversationId,
            boolean adaptiveRetry,
            SseEmitter emitter,
            AtomicBoolean closed) {
        try {
            ExecutionPlan plan = prepareExecution(principal, question, conversationId, adaptiveRetry);

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("conversationId", plan.conversationId());
            metadata.put("rewrittenQuery", plan.rewrittenQuery());
            metadata.put("reranked", plan.reranked());
            metadata.put("model", ragConfig.getChatModel());
            metadata.put("sources", plan.sources());
            metadata.put("steps", plan.steps());
            sendEvent(emitter, closed, "metadata", metadata);

            if (!plan.hasEvidence()) {
                sendEvent(emitter, closed, "token", Map.of("text", EMPTY_ANSWER));
                persistConversationIfNeeded(principal, plan.conversationId(), question, EMPTY_ANSWER, List.of(), plan.steps());
                long latencyMs = System.currentTimeMillis() - plan.startTime();
                sendEvent(emitter, closed, "done", Map.of(
                        "latencyMs", latencyMs,
                        "model", ragConfig.getChatModel(),
                        "answer", EMPTY_ANSWER
                ));
                if (!closed.get()) {
                    emitter.complete();
                }
                return;
            }

            long genStart = System.currentTimeMillis();
            StringBuilder fullAnswer = new StringBuilder();
            aiClient.streamChat(plan.prompt())
                    .takeWhile(chunk -> !closed.get())
                    .doOnNext(chunk -> {
                        if (chunk != null && !chunk.isEmpty()) {
                            fullAnswer.append(chunk);
                            sendEvent(emitter, closed, "token", Map.of("text", chunk));
                        }
                    })
                    .blockLast();

            if (!closed.get()) {
                String answer = fullAnswer.toString();
                long genMs = System.currentTimeMillis() - genStart;
                List<RagQueryResponse.AgentStep> allSteps = new ArrayList<>(plan.steps());
                allSteps.add(new RagQueryResponse.AgentStep("generate", "流式生成回答完成", genMs));
                persistConversationIfNeeded(principal, plan.conversationId(), question, answer, plan.sources(), allSteps);

                long latencyMs = System.currentTimeMillis() - plan.startTime();
                sendEvent(emitter, closed, "done", Map.of(
                        "latencyMs", latencyMs,
                        "model", ragConfig.getChatModel(),
                        "answer", answer
                ));
                emitter.complete();
            }
        } catch (Exception ex) {
            logger.error("SSE stream query failed: tenant={}, error={}", principal.tenantId(), ex.getMessage(), ex);
            sendEvent(emitter, closed, "error", Map.of("message", "问答流式生成失败，请稍后重试"));
            if (!closed.get()) {
                emitter.complete();
            }
        }
    }

    private void sendEvent(SseEmitter emitter, AtomicBoolean closed, String eventName, Object payload) {
        if (closed.get()) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(payload);
            emitter.send(SseEmitter.event()
                    .name(eventName)
                    .data(json, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException ex) {
            closed.set(true);
            logger.debug("SSE client disconnected while sending event {}: {}", eventName, ex.getMessage());
        }
    }

    private ExecutionPlan prepareExecution(
            TenantPrincipal principal,
            String question,
            String requestedConversationId,
            boolean adaptiveRetry) {
        if (question == null || question.trim().isEmpty()) {
            throw new IllegalArgumentException("问题不能为空");
        }

        int questionHash = question.hashCode();
        logger.info("Processing RAG query: tenant={}, user={}, questionLength={}, questionHash={}",
                principal.tenantId(), principal.userId(), question.length(), Integer.toHexString(questionHash));

        long startTime = System.currentTimeMillis();
        List<RagQueryResponse.AgentStep> steps = new ArrayList<>();

        String effectiveConvId = (requestedConversationId != null && !requestedConversationId.isBlank())
                ? requestedConversationId.trim()
                : null;
        List<ConversationMessageDto> history = List.of();
        if (effectiveConvId != null && conversationRepository != null) {
            history = conversationRepository.getRecentMessages(principal, effectiveConvId, HISTORY_LIMIT);
        }

        String searchQuery = question;
        String rewrittenQuery = null;
        if (!history.isEmpty()) {
            long rwStart = System.currentTimeMillis();
            String candidate = rewriteWithHistory(question, history);
            if (candidate != null && !candidate.equals(question)) {
                searchQuery = candidate;
                rewrittenQuery = candidate;
                steps.add(new RagQueryResponse.AgentStep(
                        "query_rewrite",
                        "结合对话历史改写检索词：" + candidate,
                        System.currentTimeMillis() - rwStart));
            }
        }

        boolean rerankEnabled = isRerankEnabled();
        int topK = ragConfig.getTopK();
        int limit = rerankEnabled ? recallLimit(topK) : topK;

        long searchStart = System.currentTimeMillis();
        List<VectorStorePort.SearchResult> searchResults = embedAndSearch(principal, searchQuery, limit);
        steps.add(new RagQueryResponse.AgentStep(
                "vector_search",
                "pgvector 租户/ACL 过滤检索召回 " + searchResults.size() + " 条",
                System.currentTimeMillis() - searchStart));

        logger.info("Found {} accessible documents after tenant/ACL filtering", searchResults.size());

        // 自适应检索重试：首次召回为空时尝试由 LLM 扩展/改写同义关键词再检一次
        if (searchResults.isEmpty() && adaptiveRetry) {
            long retryStart = System.currentTimeMillis();
            String altQuery = rewriteForAdaptiveRetry(searchQuery);
            if (altQuery != null && !altQuery.equalsIgnoreCase(searchQuery)) {
                List<VectorStorePort.SearchResult> retryHits = embedAndSearch(principal, altQuery, limit);
                steps.add(new RagQueryResponse.AgentStep(
                        "adaptive_retry",
                        "首次召回为空，自适应改写「" + altQuery + "」后命中 " + retryHits.size() + " 条",
                        System.currentTimeMillis() - retryStart));
                if (!retryHits.isEmpty()) {
                    searchResults = retryHits;
                    rewrittenQuery = altQuery;
                    searchQuery = altQuery;
                }
            }
        }

        if (searchResults.isEmpty()) {
            logger.info("No relevant documents found for tenant {}", principal.tenantId());
            return new ExecutionPlan(false, null, List.of(), steps, false, effectiveConvId, rewrittenQuery, startTime);
        }

        long rankStart = System.currentTimeMillis();
        Ranked ranked = rank(searchQuery, searchResults, topK, rerankEnabled);
        List<VectorStorePort.SearchResult> selected = ranked.results();
        steps.add(new RagQueryResponse.AgentStep(
                "rerank",
                ranked.reranked()
                        ? "DashScope 重排保留 " + selected.size() + " 条高相关片段"
                        : "按向量相似度选取 Top-" + selected.size(),
                System.currentTimeMillis() - rankStart));

        if (selected.isEmpty()) {
            logger.info("No documents left after rerank for tenant {}", principal.tenantId());
            return new ExecutionPlan(false, null, List.of(), steps, ranked.reranked(), effectiveConvId, rewrittenQuery, startTime);
        }

        List<String> docContents = new ArrayList<>();
        List<RagQueryResponse.DocumentSource> sources = new ArrayList<>();
        for (int i = 0; i < selected.size(); i++) {
            VectorStorePort.SearchResult result = selected.get(i);
            Integer pageNum = result.pageNo();
            String pageInfo = pageNum != null ? " (第" + pageNum + "页)" : "";
            docContents.add("[数据块 " + (i + 1) + "]" + pageInfo + ": " + result.content());
            sources.add(buildDocumentSource(result));
        }

        String prompt = PromptInjectionSanitizer.buildSecurePrompt(question, docContents, history);
        return new ExecutionPlan(true, prompt, sources, steps, ranked.reranked(), effectiveConvId, rewrittenQuery, startTime);
    }

    private List<VectorStorePort.SearchResult> embedAndSearch(TenantPrincipal principal, String query, int limit) {
        float[] queryEmbedding = embeddingModel.embed(query);
        if (queryEmbedding.length != ragConfig.getEmbeddingDimensions()) {
            throw new IllegalStateException(
                    "Query embedding dimension mismatch: expected " + ragConfig.getEmbeddingDimensions() +
                            ", got " + queryEmbedding.length);
        }
        return vectorStore.searchSimilar(
                principal,
                queryEmbedding,
                limit,
                ragConfig.getSimilarityThreshold()
        );
    }

    private String rewriteWithHistory(String question, List<ConversationMessageDto> history) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("请根据以下近期对话，将用户的当前问题改写为一个语义完整、不依赖代词（如“它”“这个”“上面”）的独立搜索查询。");
            sb.append("只输出改写后的查询文本，不要解释。\n\n对话历史：\n");
            for (ConversationMessageDto msg : history) {
                sb.append("USER".equalsIgnoreCase(msg.role()) ? "用户: " : "助手: ")
                        .append(msg.content()).append("\n");
            }
            sb.append("\n当前问题: ").append(question);
            String rewritten = aiClient.chat(sb.toString());
            return sanitizeRewrittenQuery(rewritten);
        } catch (Exception ex) {
            logger.debug("History query rewrite skipped due to error: {}", ex.getMessage());
            return null;
        }
    }

    private String rewriteForAdaptiveRetry(String originalQuery) {
        try {
            String prompt = "用户检索知识库未命中结果，请提取核心概念并换用更通用或同义的中文/英文关键词改写检索词（不超过30字）。" +
                    "只输出改写后的检索词本身，不要任何标点前缀或解释：\n" + originalQuery;
            String rewritten = aiClient.chat(prompt);
            return sanitizeRewrittenQuery(rewritten);
        } catch (Exception ex) {
            logger.debug("Adaptive retry rewrite skipped: {}", ex.getMessage());
            return null;
        }
    }

    private static String sanitizeRewrittenQuery(String raw) {
        if (raw == null) {
            return null;
        }
        String cleaned = raw.trim().replaceAll("^[\"“”']+|[\"“”']+$", "").trim();
        if (cleaned.isEmpty() || cleaned.length() > 300) {
            return null;
        }
        return cleaned;
    }

    private void persistConversationIfNeeded(
            TenantPrincipal principal,
            String conversationId,
            String question,
            String answer,
            List<RagQueryResponse.DocumentSource> sources,
            List<RagQueryResponse.AgentStep> steps) {
        if (conversationId == null || conversationRepository == null) {
            return;
        }
        try {
            conversationRepository.appendTurn(principal, conversationId, question, answer, sources, steps);
        } catch (Exception ex) {
            logger.warn("Failed to persist conversation turn: convId={}, error={}", conversationId, ex.getMessage());
        }
    }

    /**
     * 关闭重排时按向量相似度取 topK。打开时先重排再按 min-score 截断。
     * 超时、5xx 或解析失败回退到 Noop，并计数 rag.rerank.fallback。
     */
    private Ranked rank(
            String question,
            List<VectorStorePort.SearchResult> recalled,
            int topK,
            boolean rerankEnabled) {
        if (!rerankEnabled) {
            return new Ranked(unwrap(noopReranker.rerank(question, recalled, topK)), false);
        }
        RagConfig.Rerank settings = ragConfig.getRerank();
        String provider = settings.getProvider();
        boolean dashscope = provider == null || provider.isBlank() || "dashscope".equalsIgnoreCase(provider);
        if (!dashscope || dashScopeReranker == null) {
            logger.warn("Rerank enabled but provider is unavailable, using vector order: provider={}", provider);
            fallbackCounter.increment();
            return new Ranked(unwrap(noopReranker.rerank(question, recalled, topK)), false);
        }
        try {
            List<RerankerPort.Scored> scored = dashScopeReranker.rerank(question, recalled, topK);
            return new Ranked(aboveMinScore(scored), true);
        } catch (RerankFailedException ex) {
            logger.warn("Rerank failed, falling back to vector similarity: {}", ex.toString());
            fallbackCounter.increment();
            return new Ranked(unwrap(noopReranker.rerank(question, recalled, topK)), false);
        }
    }

    private List<VectorStorePort.SearchResult> aboveMinScore(List<RerankerPort.Scored> scored) {
        double minScore = ragConfig.getRerank().getMinScore();
        List<VectorStorePort.SearchResult> kept = new ArrayList<>();
        for (RerankerPort.Scored hit : scored) {
            if (hit.score() >= minScore) {
                kept.add(hit.result());
                logger.info("Rerank kept chunk {} score={}", hit.result().id(), hit.score());
            } else {
                logger.info("Rerank dropped chunk {} score={} minScore={}",
                        hit.result().id(), hit.score(), minScore);
            }
        }
        return kept;
    }

    private static List<VectorStorePort.SearchResult> unwrap(List<RerankerPort.Scored> scored) {
        List<VectorStorePort.SearchResult> results = new ArrayList<>(scored.size());
        for (RerankerPort.Scored hit : scored) {
            results.add(hit.result());
        }
        return results;
    }

    private boolean isRerankEnabled() {
        RagConfig.Rerank rerank = ragConfig.getRerank();
        return rerank != null && rerank.isEnabled();
    }

    private int recallLimit(int topK) {
        int recall = ragConfig.getRecallTopN();
        if (recall < topK) {
            return topK;
        }
        return recall;
    }

    /**
     * 构建文档来源（白名单字段）
     */
    private RagQueryResponse.DocumentSource buildDocumentSource(VectorStorePort.SearchResult result) {
        String content = result.content();
        String excerpt = content.length() > 200
                ? content.substring(0, 200) + "..."
                : content;

        String metadata = result.metadata();
        String fileName = extractJsonField(metadata, "file_name");
        String source = extractJsonField(metadata, "source");
        String contentType = extractJsonField(metadata, "content_type");

        return new RagQueryResponse.DocumentSource(
                excerpt,
                source,
                fileName,
                result.pageNo(),
                result.similarity(),
                contentType
        );
    }

    private String extractJsonField(String json, String fieldName) {
        if (json == null || json.isEmpty()) {
            return null;
        }

        String key = "\"" + fieldName + "\"";
        int keyAt = json.indexOf(key);
        if (keyAt < 0) {
            return null;
        }
        int cursor = keyAt + key.length();
        while (cursor < json.length() && Character.isWhitespace(json.charAt(cursor))) {
            cursor++;
        }
        if (cursor >= json.length() || json.charAt(cursor) != ':') {
            return null;
        }
        cursor++;
        while (cursor < json.length() && Character.isWhitespace(json.charAt(cursor))) {
            cursor++;
        }
        if (cursor >= json.length() || json.charAt(cursor) != '"') {
            return null;
        }
        int start = cursor + 1;
        int end = json.indexOf('"', start);
        if (end < 0) {
            return null;
        }
        return json.substring(start, end);
    }

    private record Ranked(List<VectorStorePort.SearchResult> results, boolean reranked) {}

    private record ExecutionPlan(
            boolean hasEvidence,
            String prompt,
            List<RagQueryResponse.DocumentSource> sources,
            List<RagQueryResponse.AgentStep> steps,
            boolean reranked,
            String conversationId,
            String rewrittenQuery,
            long startTime
    ) {}
}
