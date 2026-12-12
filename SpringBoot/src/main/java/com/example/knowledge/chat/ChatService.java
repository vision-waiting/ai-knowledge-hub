package com.example.knowledge.chat;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.example.knowledge.common.BusinessException;
import com.example.knowledge.agent.PythonAgents;
import com.example.knowledge.agent.AgentChatRuns;
import org.springframework.dao.DuplicateKeyException;
import java.util.UUID;
import com.example.knowledge.common.ErrorCode;
import com.example.knowledge.entity.AiUsageLog;
import com.example.knowledge.entity.ChatMessage;
import com.example.knowledge.entity.ChatSession;
import com.example.knowledge.mapper.AiUsageLogMapper;
import com.example.knowledge.mapper.ChatMessageMapper;
import com.example.knowledge.mapper.ChatSessionMapper;
import com.example.knowledge.rag.*;
import com.example.knowledge.security.JwtPrincipal;
import com.example.knowledge.service.PermissionService;
import com.example.knowledge.vo.ChatMessageVO;
import com.example.knowledge.vo.ChatSessionVO;
import com.example.knowledge.dto.ChatFeedbackRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.IntStream;

@Service
public class ChatService {
    private final HybridRetriever retriever;
    private final AiService aiService;
    private final CitationBuilder citationBuilder;
    private final ChatSessionMapper sessionMapper;
    private final ChatMessageMapper messageMapper;
    private final QueryRewriteService rewriteService;
    private final PermissionService permissionService;
    private final AiUsageLogMapper aiUsageLogMapper;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Set<Long> activeSessions = ConcurrentHashMap.newKeySet();
    private static final int RETRIEVAL_TOP_K = 5;
    private TransactionTemplate transactions;
    private ChatModelRouter models;
    @Autowired private PythonAgents agents;
    @Autowired private AgentChatRuns runs;

    @Autowired
    void setModels(ChatModelRouter models) { this.models = models; }

    public ChatService(HybridRetriever retriever, AiService aiService, CitationBuilder citationBuilder, ChatSessionMapper sessionMapper,
                       ChatMessageMapper messageMapper, QueryRewriteService rewriteService, PermissionService permissionService) {
        this(retriever, aiService, citationBuilder, sessionMapper, messageMapper, rewriteService, permissionService, null);
    }

    @Autowired
    public ChatService(HybridRetriever retriever, AiService aiService, CitationBuilder citationBuilder, ChatSessionMapper sessionMapper,
                       ChatMessageMapper messageMapper, QueryRewriteService rewriteService, PermissionService permissionService,
                       AiUsageLogMapper aiUsageLogMapper) {
        this.retriever = retriever; this.aiService = aiService; this.citationBuilder = citationBuilder;
        this.sessionMapper = sessionMapper; this.messageMapper = messageMapper; this.rewriteService = rewriteService;
        this.permissionService = permissionService; this.aiUsageLogMapper = aiUsageLogMapper;
    }

    @Autowired
    void setTransactionManager(PlatformTransactionManager manager) { this.transactions = new TransactionTemplate(manager); }

    public ChatAnswer answer(Long knowledgeBaseId, String question, JwtPrincipal user, Long sessionId) {
        return answerStream(knowledgeBaseId, question, user, sessionId, ignored -> {}, () -> false);
    }

    public ChatAnswer answerStream(Long knowledgeBaseId, String question, JwtPrincipal user, Long sessionId,
                                  Consumer<String> onChunk, BooleanSupplier cancelled) {
        return answerStream(knowledgeBaseId, question, user, sessionId, onChunk, cancelled, ignored -> {});
    }

    public ChatAnswer answerStream(Long knowledgeBaseId, String question, JwtPrincipal user, Long sessionId,
                                  Consumer<String> onChunk, BooleanSupplier cancelled, Consumer<ChatMetadata> onMetadata) {
        return answerStream(knowledgeBaseId, question, user, sessionId, onChunk, cancelled, onMetadata, null, ignored -> {});
    }

    public ChatAnswer answerStream(Long knowledgeBaseId, String question, JwtPrincipal user, Long sessionId,
                                  Consumer<String> onChunk, BooleanSupplier cancelled, Consumer<ChatMetadata> onMetadata,
                                  String provider, Consumer<String> onStatus) {
        return answerStream(knowledgeBaseId, question, user, sessionId, onChunk, cancelled, onMetadata, provider, onStatus, null,
                System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(PythonAgents.QA_BUDGET_MS));
    }

    public ChatAnswer answerStream(Long knowledgeBaseId, String question, JwtPrincipal user, Long sessionId,
                                  Consumer<String> onChunk, BooleanSupplier cancelled, Consumer<ChatMetadata> onMetadata,
                                  String provider, Consumer<String> onStatus, UUID requestId, long deadline) {
        validate(knowledgeBaseId, question, user);
        boolean useAgent = "python".equals(provider);
        if (useAgent && (agents == null || !agents.enabled())) throw new BusinessException(ErrorCode.AI_UNAVAILABLE, "Python Agent 尚未配置");
        ChatModelRouter.Selection selected = models == null || useAgent ? null : models.select(provider);
        checkCancelled(cancelled);
        String normalizedQuestion = question.trim();
        UUID runId = useAgent ? (requestId == null ? UUID.randomUUID() : requestId) : null;
        String fingerprint = useAgent ? runs.fingerprint(knowledgeBaseId, sessionId, normalizedQuestion) : null;
        Long actualSessionId;
        try {
            actualSessionId = inTransaction(() -> {
                Long id = ensureSession(knowledgeBaseId, normalizedQuestion, user, sessionId);
                if (runId != null) runs.create(user.userId(), runId, id, fingerprint);
                return id;
            });
        } catch (DuplicateKeyException duplicate) {
            if (runId == null) throw duplicate;
            var run = runs.get(user.userId(), runId);
            if (!run.fingerprint().equals(fingerprint) || !"SUCCEEDED".equals(run.state()))
                throw new BusinessException(ErrorCode.CONFLICT, "请求参数不同或任务尚无可回放结果：" + run.state());
            requireSession(run.sessionId(), user);
            var saved = messageMapper.selectById(run.messageId());
            if (saved == null || !saved.getSessionId().equals(run.sessionId())) throw new BusinessException(ErrorCode.NOT_FOUND);
            checkCancelled(cancelled);
            onChunk.accept(saved.getContent());
            onMetadata.accept(new ChatMetadata(run.sessionId(), saved.getMode(), saved.getId(), readTrace(saved.getRetrievalJson()), saved.getModel()));
            return new ChatAnswer(run.sessionId(), saved.getContent(), saved.getMode(), readCitations(saved.getCitationsJson()));
        }
        if (!activeSessions.add(actualSessionId)) {
            if (runId != null) runs.fail(user.userId(), runId, false);
            throw new BusinessException(ErrorCode.CONFLICT, "该会话正在生成回答，请稍后重试");
        }
        try {
            List<ChatMessage> history = messageMapper.selectList(new QueryWrapper<ChatMessage>()
                    .eq("session_id", actualSessionId).orderByDesc("id").last("limit 10"));
            history = history == null ? List.of() : history;
            String rewritten = rewriteService.rewriteConversation(normalizedQuestion, history);
            List<ConversationMessage> conversation = conversation(history);
            checkCancelled(cancelled);
            inTransaction(() -> { saveMessage(actualSessionId, "USER", normalizedQuestion, null, List.of(), null); touchSession(actualSessionId); return null; });
            String smallTalkReply = SmallTalk.reply(normalizedQuestion);
            long retrievalStarted = System.nanoTime();
            if (useAgent && smallTalkReply == null) {
                PythonAgents.Answer result = agents.answer(runId.toString(), normalizedQuestion, rewritten, conversation, query -> {
                    permissionService.requireKnowledgeBaseAccess(knowledgeBaseId, user, false);
                    return retriever.retrieve(knowledgeBaseId, query, RETRIEVAL_TOP_K);
                }, cancelled, onStatus, deadline);
                permissionService.requireKnowledgeBaseAccess(knowledgeBaseId, user, false);
                boolean sufficient = !result.sources().isEmpty();
                String mode = sufficient ? PythonAgents.MODE : "INSUFFICIENT_CONTEXT";
                var trace = RetrievalTrace.of(result.query(), RETRIEVAL_TOP_K, result.retrieval(), result.searchMs());
                var citations = IntStream.range(0, result.sources().size())
                        .mapToObj(i -> citationBuilder.build(result.sources().get(i).chunk(), i + 1)).toList();
                var paragraphs = sufficient ? result.paragraphs() : List.of(AiService.INSUFFICIENT_CONTEXT);
                recordAiUsage(user, PythonAgents.MODE, result.model(), (System.nanoTime() - retrievalStarted) / 1_000_000, true, null);
                for (int i = 0; i < paragraphs.size(); i++) {
                    checkCancelled(cancelled);
                    onChunk.accept((i == 0 ? "" : "\n\n") + paragraphs.get(i));
                }
                return finishAnswer(actualSessionId, user, String.join("\n\n", paragraphs), mode, citations, trace,
                        result.model(), cancelled, onMetadata, runId);
            }
            RetrievalResult retrieval = smallTalkReply == null
                    ? retriever.retrieve(knowledgeBaseId, rewritten, RETRIEVAL_TOP_K) : new RetrievalResult(List.of(), false);
            RetrievalTrace trace = smallTalkReply == null
                    ? RetrievalTrace.of(rewritten, RETRIEVAL_TOP_K, retrieval, (System.nanoTime() - retrievalStarted) / 1_000_000) : null;
            checkCancelled(cancelled);
            String answer;
            String mode;
            String model;
            List<Citation> citations;
            if (smallTalkReply != null) {
                answer = smallTalkReply;
                mode = "SMALL_TALK";
                model = null;
                citations = List.of();
                onChunk.accept(answer);
            } else if (!retrieval.sufficient()) {
                answer = AiService.INSUFFICIENT_CONTEXT;
                mode = "INSUFFICIENT_CONTEXT";
                model = null;
                citations = List.of();
                onChunk.accept(answer);
            } else {
                long started = System.currentTimeMillis();
                try {
                    StringBuilder streamed = new StringBuilder();
                    AiRequest request = new AiRequest(normalizedQuestion, retrieval.items(), true, conversation);
                    Consumer<String> fragments = fragment -> {
                        checkCancelled(cancelled);
                        streamed.append(fragment);
                        onChunk.accept(fragment);
                    };
                    AiResponse response = selected == null ? aiService.stream(request, fragments, cancelled)
                            : models.stream(selected, request, fragments, cancelled, onStatus);
                    checkCancelled(cancelled);
                    answer = streamed.isEmpty() ? response.answer() : streamed.toString();
                    mode = response.mode();
                    model = selected == null ? null : selected.model();
                    if (answer == null || answer.isBlank()) throw new BusinessException(ErrorCode.AI_UNAVAILABLE);
                    if (streamed.isEmpty()) onChunk.accept(answer);
                    recordAiUsage(user, mode, model, System.currentTimeMillis() - started, true, null);
                } catch (RuntimeException exception) {
                    recordAiUsage(user, selected == null ? aiService.mode() : selected.mode(), selected == null ? null : selected.model(), System.currentTimeMillis() - started, false,
                            exception instanceof CancellationException ? "请求已取消" : "AI 请求失败");
                    throw exception;
                }
                citations = IntStream.range(0, Math.min(5, retrieval.items().size()))
                        .mapToObj(index -> citationBuilder.build(retrieval.items().get(index).chunk(), index + 1)).toList();
            }
            return finishAnswer(actualSessionId, user, answer, mode, citations, trace, model, cancelled, onMetadata, runId);
        } catch (RuntimeException problem) {
            if (runId != null) runs.fail(user.userId(), runId, cancelled.getAsBoolean() || problem instanceof CancellationException);
            throw problem;
        } finally { activeSessions.remove(actualSessionId); }
    }

    private ChatAnswer finishAnswer(Long actualSessionId, JwtPrincipal user, String answer, String mode,
                                    List<Citation> citations, RetrievalTrace trace, String model,
                                    BooleanSupplier cancelled, Consumer<ChatMetadata> onMetadata, UUID runId) {
        checkCancelled(cancelled);
        Long savedAnswerId = inTransaction(() -> {
            requireSession(actualSessionId, user);
            Long messageId = saveMessage(actualSessionId, "ASSISTANT", answer, mode, citations, trace, model);
            if (runId != null) runs.complete(user.userId(), runId, messageId);
            touchSession(actualSessionId);
            return messageId;
        });
        onMetadata.accept(new ChatMetadata(actualSessionId, mode, savedAnswerId, trace, model));
        return new ChatAnswer(actualSessionId, answer, mode, citations);
    }

    public record RunStatus(String state, long sessionId, Long messageId) {}
    public RunStatus runStatus(UUID id, JwtPrincipal user) {
        var run = runs.get(user.userId(), id);
        var session = requireSession(run.sessionId(), user);
        permissionService.requireKnowledgeBaseAccess(session.getKnowledgeBaseId(), user, false);
        return new RunStatus(run.state(), run.sessionId(), run.messageId());
    }

    public void validate(Long knowledgeBaseId, String question, JwtPrincipal user) {
        if (user == null) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        if (knowledgeBaseId == null || knowledgeBaseId < 1 || question == null || question.isBlank() || question.length() > 4000)
            throw new BusinessException(ErrorCode.BAD_REQUEST, "问题不能为空且不能超过 4000 字");
        permissionService.requireKnowledgeBaseAccess(knowledgeBaseId, user, false);
    }

    public List<ChatSessionVO> listSessions(JwtPrincipal user) {
        List<ChatSession> sessions = sessionMapper.selectList(new QueryWrapper<ChatSession>()
                .eq("user_id", user.userId()).orderByDesc("updated_at", "id"));
        return sessions == null ? List.of() : sessions.stream().map(item -> new ChatSessionVO(item.getId(), item.getUserId(),
                item.getKnowledgeBaseId(), item.getTitle(), item.getCreatedAt(), item.getUpdatedAt())).toList();
    }

    public List<ChatMessageVO> listMessages(Long sessionId, JwtPrincipal user) {
        ChatSession session = requireSession(sessionId, user);
        permissionService.requireKnowledgeBaseAccess(session.getKnowledgeBaseId(), user, false);
        List<ChatMessage> messages = messageMapper.selectList(new QueryWrapper<ChatMessage>().eq("session_id", sessionId).orderByAsc("id"));
        return messages == null ? List.of() : messages.stream().map(item -> new ChatMessageVO(item.getId(), item.getSessionId(),
                item.getRole(), item.getContent(), item.getTokenCount(), item.getCreatedAt(), item.getMode(), readCitations(item.getCitationsJson()), item.getFeedback(), item.getFeedbackReason(),
                readTrace(item.getRetrievalJson()), item.getModel())).toList();
    }

    public void deleteSession(Long sessionId, JwtPrincipal user) {
        requireSession(sessionId, user);
        if (!activeSessions.add(sessionId)) throw new BusinessException(ErrorCode.CONFLICT, "该会话正在生成回答，请稍后重试");
        try {
            inTransaction(() -> {
                requireSession(sessionId, user);
                messageMapper.delete(new QueryWrapper<ChatMessage>().eq("session_id", sessionId));
                sessionMapper.deleteById(sessionId);
                return null;
            });
        } finally { activeSessions.remove(sessionId); }
    }

    public void feedback(Long messageId, ChatFeedbackRequest request, JwtPrincipal user) {
        ChatMessage message = messageMapper.selectById(messageId);
        if (message == null || !"ASSISTANT".equals(message.getRole())) throw new BusinessException(ErrorCode.NOT_FOUND);
        ChatSession session = requireSession(message.getSessionId(), user);
        permissionService.requireKnowledgeBaseAccess(session.getKnowledgeBaseId(), user, false);
        String value = request.feedback().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("HELPFUL", "NOT_HELPFUL").contains(value)) throw new BusinessException(ErrorCode.BAD_REQUEST, "反馈类型不合法");
        messageMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<ChatMessage>()
                .eq("id", messageId).set("feedback", value).set("feedback_reason", request.reason())
                .set("feedback_status", "NOT_HELPFUL".equals(value) ? "OPEN" : null));
    }

    private Long ensureSession(Long knowledgeBaseId, String question, JwtPrincipal user, Long sessionId) {
        if (sessionId != null) {
            ChatSession existing = requireSession(sessionId, user);
            if (!knowledgeBaseId.equals(existing.getKnowledgeBaseId()))
                throw new BusinessException(ErrorCode.BAD_REQUEST, "会话不属于当前知识库");
            return sessionId;
        }
        ChatSession session = new ChatSession();
        session.setUserId(user.userId()); session.setKnowledgeBaseId(knowledgeBaseId);
        session.setTitle(question.substring(0, question.offsetByCodePoints(0, Math.min(question.codePointCount(0, question.length()), 60))));
        session.setCreatedAt(LocalDateTime.now()); session.setUpdatedAt(session.getCreatedAt());
        sessionMapper.insert(session);
        if (session.getId() == null) throw new IllegalStateException("Session creation did not return an ID");
        return session.getId();
    }

    private ChatSession requireSession(Long sessionId, JwtPrincipal user) {
        ChatSession session = sessionMapper.selectById(sessionId);
        if (session == null) throw new BusinessException(ErrorCode.NOT_FOUND);
        if (user == null || !user.userId().equals(session.getUserId())) throw new BusinessException(ErrorCode.FORBIDDEN);
        return session;
    }

    private List<ConversationMessage> conversation(List<ChatMessage> descendingHistory) {
        List<ChatMessage> chronological = new ArrayList<>(descendingHistory);
        Collections.reverse(chronological);
        return chronological.stream().filter(message -> "USER".equals(message.getRole()) || "ASSISTANT".equals(message.getRole()))
                .filter(message -> message.getContent() != null && !message.getContent().isBlank())
                .map(message -> new ConversationMessage(message.getRole().toLowerCase(Locale.ROOT),
                        message.getContent().substring(0, Math.min(message.getContent().length(), 4000)))).toList();
    }

    private Long saveMessage(Long sessionId, String role, String content, String mode, List<Citation> citations, RetrievalTrace trace) {
        return saveMessage(sessionId, role, content, mode, citations, trace, null);
    }

    private Long saveMessage(Long sessionId, String role, String content, String mode, List<Citation> citations, RetrievalTrace trace, String model) {
        ChatMessage message = new ChatMessage(); message.setSessionId(sessionId); message.setRole(role); message.setContent(content);
        message.setModel(model);
        message.setMode(mode); message.setCreatedAt(LocalDateTime.now());
        try {
            message.setCitationsJson(objectMapper.writeValueAsString(citations));
            if (trace != null) message.setRetrievalJson(objectMapper.writeValueAsString(trace));
        }
        catch (JsonProcessingException exception) { throw new IllegalStateException("Could not serialize citations", exception); }
        messageMapper.insert(message);
        return message.getId();
    }

    private List<Citation> readCitations(String json) {
        if (json == null || json.isBlank()) return List.of();
        try { return objectMapper.readValue(json, new TypeReference<List<Citation>>() {}); }
        catch (JsonProcessingException exception) { throw new IllegalStateException("Stored citations are invalid", exception); }
    }

    /** The trace is diagnostic only: an unreadable value must never hide the conversation itself. */
    private RetrievalTrace readTrace(String json) {
        if (json == null || json.isBlank()) return null;
        try { return objectMapper.readValue(json, RetrievalTrace.class); }
        catch (JsonProcessingException exception) { return null; }
    }

    private void touchSession(Long sessionId) {
        ChatSession update = new ChatSession(); update.setId(sessionId); update.setUpdatedAt(LocalDateTime.now()); sessionMapper.updateById(update);
    }

    private void recordAiUsage(JwtPrincipal user, String mode, String model, long duration, boolean success, String error) {
        if (aiUsageLogMapper == null) return;
        AiUsageLog log = new AiUsageLog(); log.setUserId(user.userId()); log.setMode(mode); log.setDurationMs(duration);
        log.setModel(model);
        log.setSuccess(success ? 1 : 0); log.setErrorMessage(error); aiUsageLogMapper.insert(log);
    }

    private <T> T inTransaction(Supplier<T> work) { return transactions == null ? work.get() : transactions.execute(status -> work.get()); }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException("Chat request cancelled");
    }
}
