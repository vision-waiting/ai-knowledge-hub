package com.example.knowledge.chat;

import com.example.knowledge.controller.ChatController;
import com.example.knowledge.rag.CitationBuilder;
import com.example.knowledge.rag.HybridRetriever;
import com.example.knowledge.mapper.ChatMessageMapper;
import com.example.knowledge.mapper.ChatSessionMapper;
import com.example.knowledge.rag.AiService;
import com.example.knowledge.service.PermissionService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;

class ChatControllerSseTest {
    @Test void agentStreamAllowsTwoFullInferenceRoundsAndTimeToCommit() {
        var controller = new ChatController(mock(ChatService.class));
        var emitter = controller.stream(null, 3L, "问题", null, "python", java.util.UUID.randomUUID());
        org.junit.jupiter.api.Assertions.assertTrue(emitter.getTimeout() > 2 * 110_000L);
        emitter.complete();
    }
    @Test
    void streamReturnsSseEmitter() {
        ChatService service = new ChatService(mock(HybridRetriever.class), mock(AiService.class), mock(CitationBuilder.class), mock(ChatSessionMapper.class), mock(ChatMessageMapper.class), new QueryRewriteService(), mock(PermissionService.class));
        assertNotNull(new ChatController(service).stream(1L, 3L, "问题", null));
    }
}
