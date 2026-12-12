package com.example.knowledge.rag;

import com.example.knowledge.entity.Document;
import com.example.knowledge.entity.DocumentChunk;
import com.example.knowledge.mapper.DocumentChunkMapper;
import com.example.knowledge.mapper.DocumentMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest @ActiveProfiles("test") @Transactional
class LocalVectorStoreIntegrationTest {
    @Autowired DocumentChunkMapper chunks;
    @Autowired DocumentMapper documents;

    @Test void reusesIndexedVectorsAcrossInstancesAndBackfillsLegacyChunksInOneBatch() {
        Document doc = new Document(); doc.setKnowledgeBaseId(98001L); doc.setFileName("local.txt");
        doc.setFilePath("test"); doc.setStatus("SUCCESS"); documents.insert(doc);
        var embedding = spy(new LocalEmbeddingService());
        var store = new LocalVectorStore(chunks, embedding);
        var vector = new LocalEmbeddingService().embed("indexed");
        for (int i = 0; i < 3; i++) {
            var chunk = new DocumentChunk(); chunk.setKnowledgeBaseId(doc.getKnowledgeBaseId());
            chunk.setDocumentId(doc.getId()); chunk.setChunkIndex(i);
            chunk.setContent(i == 0 ? "indexed" : "legacy " + i); chunks.insert(chunk);
            if (i == 0) store.upsert(chunk, vector);
        }
        assertEquals(1, store.search(doc.getKnowledgeBaseId(), vector, 1).size());
        verify(embedding, never()).embed("indexed");
        verify(embedding).embedBatch(List.of("legacy 1", "legacy 2"));
        clearInvocations(embedding);
        var restarted = new LocalVectorStore(chunks, embedding);
        assertEquals("indexed", restarted.search(doc.getKnowledgeBaseId(), vector, 1).getFirst().chunk().getContent());
        verifyNoInteractions(embedding);
        restarted.configure(new org.springframework.mock.env.MockEnvironment()
                .withProperty("knowledge.ai.embedding-enabled", "true")
                .withProperty("knowledge.ai.embedding-base-url", "http://localhost")
                .withProperty("knowledge.ai.embedding-model", "different-model"));
        restarted.search(doc.getKnowledgeBaseId(), vector, 1);
        verify(embedding).embedBatch(List.of("indexed", "legacy 1", "legacy 2"));
    }
}
