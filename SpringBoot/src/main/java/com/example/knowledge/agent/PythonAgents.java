package com.example.knowledge.agent;

import com.example.knowledge.common.BusinessException;
import com.example.knowledge.common.ErrorCode;
import com.example.knowledge.intelligence.IntelligenceModels.SourceCoverage;
import com.example.knowledge.rag.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import jakarta.annotation.PreDestroy;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.*;
import java.util.stream.IntStream;

@Component
public class PythonAgents {
    public static final String MODE = "PYTHON_AGENT";
    private static final long CALL_LIMIT_MS = 110_000;
    public static final long QA_BUDGET_MS = 2 * CALL_LIMIT_MS + 10_000;
    private final String baseUrl;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("agent-deadlines-", 0).factory());

    public PythonAgents(@Value("${knowledge.agent-url:}") String baseUrl, ObjectMapper json) {
        this.baseUrl = baseUrl.strip().replaceAll("/+$", "");
        this.json = json;
    }

    public boolean enabled() { return !baseUrl.isEmpty(); }

    public record Answer(String query, RetrievalResult retrieval, long searchMs, List<RetrievedChunk> sources,
                         List<String> paragraphs, String model) {}
    private record Evidence(int index, Long document, String text) {}

    public Answer answer(String runId, String question, String initialQuery, List<ConversationMessage> history,
                         Function<String, RetrievalResult> search, BooleanSupplier cancelled, Consumer<String> status, long deadline) {
        String query = initialQuery;
        long searchNanos = 0;
        for (int attempt = 0; attempt <= 1; attempt++) {
            checkCancelled(cancelled);
            remainingMs(deadline);
            status.accept(attempt == 0 ? "知识问答 Agent 正在核查资料" : "知识问答 Agent 正在补查缺失证据");
            long start = System.nanoTime();
            RetrievalResult retrieval = search.apply(query);
            searchNanos += System.nanoTime() - start;
            long searchMs = TimeUnit.NANOSECONDS.toMillis(searchNanos);
            List<RetrievedChunk> chunks = retrieval.items();
            checkCancelled(cancelled);
            JsonNode result = call("qa", runId, Map.of("question", question, "history", history, "attempt", attempt,
                    "sources", evidence(chunks)), () -> {
                        checkCancelled(cancelled);
                        status.accept("知识问答 Agent 正在核对原文依据");
                    }, deadline);
            checkCancelled(cancelled);
            String model = requiredText(result, "model");
            switch (requiredText(result, "action")) {
                case "refuse" -> { return new Answer(query, retrieval, searchMs, List.of(), List.of(), model); }
                case "search" -> {
                    String next = requiredText(result, "query");
                    if (attempt > 0 || next.length() > 500 || next.equalsIgnoreCase(query))
                        return new Answer(query, retrieval, searchMs, List.of(), List.of(), model);
                    query = next;
                }
                case "answer" -> {
                    List<RetrievedChunk> used = new ArrayList<>();
                    List<String> paragraphs = new ArrayList<>();
                    for (JsonNode claim : array(result, "claims")) {
                        RetrievedChunk hit = checkedSource(claim, chunks, null);
                        if (!used.contains(hit)) used.add(hit);
                        paragraphs.add(requiredText(claim, "statement") + " [" + (used.indexOf(hit) + 1) + "]");
                    }
                    if (used.isEmpty()) throw invalid();
                    return new Answer(query, retrieval, searchMs, List.copyOf(used), List.copyOf(paragraphs), model);
                }
                default -> throw invalid();
            }
        }
        throw invalid();
    }

    public record Comparison(String content, List<SourceCoverage> coverage) {}

    public Comparison compare(String focus, List<RetrievedChunk> chunks, List<SourceCoverage> sources) {
        Map<Long, String> documents = new LinkedHashMap<>();
        sources.forEach(s -> documents.put(s.documentId(), s.fileName()));
        JsonNode result = call("compare", UUID.randomUUID().toString(), Map.of("focus", focus, "sources",
                evidence(chunks), "documents", documents), () -> {}, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CALL_LIMIT_MS));
        JsonNode lengths = array(result, "readLengths");
        if (lengths.size() != chunks.size()) throw invalid();
        Map<Long, IntSummaryStatistics> read = new HashMap<>();
        for (int i = 0; i < chunks.size(); i++) {
            var chunk = chunks.get(i).chunk();
            var length = lengths.get(i);
            if (!length.isInt() || length.intValue() < 0 || length.intValue() > chunk.getContent().length()) throw invalid();
            int n = length.intValue();
            if (n == 0) continue;
            if (Character.isHighSurrogate(chunk.getContent().charAt(n - 1))) throw invalid();
            read.computeIfAbsent(chunk.getDocumentId(), ignored -> new IntSummaryStatistics()).accept(n);
        }
        List<SourceCoverage> coverage = sources.stream().map(source -> {
            var stats = read.get(source.documentId());
            if (stats == null) throw invalid();
            return new SourceCoverage(source.documentId(), source.fileName(), (int) stats.getCount(),
                    source.totalChunks(), (int) stats.getSum(), source.totalCharacters());
        }).toList();
        StringBuilder content = new StringBuilder();
        for (JsonNode row : array(result, "rows")) {
            content.append("## ").append(requiredText(row, "label")).append("\n");
            Set<Long> seen = new HashSet<>();
            for (JsonNode cell : array(row, "cells")) {
                long doc = cell.path("document").asLong();
                if (!documents.containsKey(doc) || !seen.add(doc)) throw invalid();
                content.append("\n**").append(documents.get(doc)).append("**\n");
                JsonNode claims = array(cell, "claims");
                if (claims.isEmpty()) content.append("在本次核查的片段中未找到依据。\n");
                for (JsonNode claim : claims) {
                    var hit = checkedSource(claim, chunks, doc);
                    int length = lengths.get(claim.get("index").intValue() - 1).intValue();
                    if (!hit.chunk().getContent().substring(0, length).contains(requiredText(claim, "quote"))) throw invalid();
                    content.append("- ").append(requiredText(claim, "statement")).append(" [")
                            .append(claim.get("index").intValue()).append("]　原文：")
                            .append(requiredText(claim, "quote")).append("\n");
                }
            }
            if (!seen.equals(documents.keySet())) throw invalid();
            content.append("\n");
        }
        if (content.isEmpty()) throw invalid();
        return new Comparison(content.toString().strip(), coverage);
    }

    private static List<Evidence> evidence(List<RetrievedChunk> chunks) {
        return IntStream.range(0, chunks.size()).mapToObj(i -> {
            var chunk = chunks.get(i).chunk();
            return new Evidence(i + 1, chunk.getDocumentId(), chunk.getContent());
        }).toList();
    }

    private static RetrievedChunk checkedSource(JsonNode claim, List<RetrievedChunk> chunks, Long document) {
        JsonNode index = claim.path("index");
        if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() < 1 || index.intValue() > chunks.size()) throw invalid();
        RetrievedChunk hit = chunks.get(index.intValue() - 1);
        if ((document != null && !document.equals(hit.chunk().getDocumentId())) ||
                !hit.chunk().getContent().contains(requiredText(claim, "quote"))) throw invalid();
        return hit;
    }

    private static long remainingMs(long deadline) {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining <= 0) throw new BusinessException(ErrorCode.AI_UNAVAILABLE, "Agent 处理超时，请稍后重试");
        return remaining;
    }

    private JsonNode call(String endpoint, String runId, Map<String, Object> fields, Runnable onProgress, long deadline) {
        if (!enabled()) throw new BusinessException(ErrorCode.AI_UNAVAILABLE, "Python Agent 尚未配置");
        Map<String, Object> payload = new LinkedHashMap<>(fields);
        payload.put("runId", runId);
        long callDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.min(CALL_LIMIT_MS, remainingMs(deadline)));
        payload.put("timeoutMs", Math.max(1, remainingMs(callDeadline) - 5_000));
        try {
            var request = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/" + endpoint)).timeout(Duration.ofMillis(remainingMs(callDeadline)))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = response.body()) {
                if (response.statusCode() != 200) throw invalid();
                var closeStream = deadlines.schedule(() -> {
                    try { stream.close(); } catch (IOException ignored) {}
                }, remainingMs(callDeadline), TimeUnit.MILLISECONDS);
                try {
                    return readFrames(new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8)), runId, onProgress);
                } finally { closeStream.cancel(false); }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("请求已取消");
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.AI_UNAVAILABLE, "Python Agent 连接失败或响应无效");
        }
    }

    JsonNode readFrames(BufferedReader reader, String runId, Runnable onProgress) throws IOException {
        int expected = 0;
        JsonNode result = null;
        for (String line; (line = reader.readLine()) != null;) {
            JsonNode frame = json.readTree(line);
            if (frame == null || !runId.equals(frame.path("runId").asText()) ||
                    !frame.path("seq").isInt() || frame.get("seq").intValue() != expected++) throw invalid();
            switch (requiredText(frame, "type")) {
                case "status", "progress" -> onProgress.run();
                case "result" -> {
                    if (result != null || !frame.path("payload").isObject()) throw invalid();
                    result = frame.get("payload");
                }
                case "done" -> {
                    if (result == null) throw invalid();
                    return result;
                }
                default -> throw invalid();
            }
        }
        throw invalid(); // A broken connection can end on a complete result frame.
    }

    @PreDestroy void close() { deadlines.shutdownNow(); http.shutdownNow(); }

    private static JsonNode array(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isArray()) throw invalid();
        return value;
    }
    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank()) throw invalid();
        return value.asText();
    }
    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.AI_UNAVAILABLE, "Python Agent 推理失败或证据校验未通过");
    }
    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException("请求已取消");
    }
}
