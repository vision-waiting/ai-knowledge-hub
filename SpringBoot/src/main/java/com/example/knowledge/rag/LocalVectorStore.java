package com.example.knowledge.rag;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.example.knowledge.entity.DocumentChunk;
import com.example.knowledge.mapper.DocumentChunkMapper;
import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Comparator;
import java.util.List;

@Component
@ConditionalOnProperty(name = "knowledge.qdrant-enabled", havingValue = "false", matchIfMissing = true)
public class LocalVectorStore implements VectorStore {
    private final DocumentChunkMapper mapper;
    private final EmbeddingService embeddingService;

    public LocalVectorStore(DocumentChunkMapper mapper, EmbeddingService embeddingService) { this.mapper = mapper; this.embeddingService = embeddingService; }

    private String embeddingKey = "hash-v1";

    @org.springframework.beans.factory.annotation.Autowired
    void configure(org.springframework.core.env.Environment env) {
        if (env.getProperty("knowledge.ai.embedding-enabled", Boolean.class, false)) {
            embeddingKey = "api:" + env.getRequiredProperty("knowledge.ai.embedding-base-url")
                    + "\n" + env.getRequiredProperty("knowledge.ai.embedding-model");
        }
    }

    @Override
    public void upsert(DocumentChunk chunk, List<Float> vector) {
        var buffer = ByteBuffer.allocate(vector.size() * Float.BYTES);
        vector.forEach(buffer::putFloat);
        String key = key(chunk);
        mapper.saveVector(chunk.getId(), chunk.getKnowledgeBaseId(), key, buffer.array());
        chunk.setLocalVector(buffer.array());
        chunk.setVectorId(key);
    }

    private String key(DocumentChunk chunk) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(embeddingKey.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            return HexFormat.of().formatHex(digest.digest(chunk.getContent().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    @Override
    public List<VectorHit> search(Long knowledgeBaseId, List<Float> queryVector, int limit) {
        if (limit <= 0) return List.of();
        var chunks = mapper.selectList(new QueryWrapper<DocumentChunk>()
                        .select("id", "knowledge_base_id", "document_id", "chunk_index", "content", "page_number",
                                "token_count", "vector_id", "local_vector")
                        .eq("knowledge_base_id", knowledgeBaseId)
                        .inSql("document_id", "SELECT id FROM document WHERE status='SUCCESS'").orderByAsc("id")).stream()
                .filter(chunk -> knowledgeBaseId.equals(chunk.getKnowledgeBaseId())).toList();
        // Backfill existing installations without making a remote request per chunk.
        var missing = chunks.stream().filter(c -> c.getLocalVector() == null ||
                c.getLocalVector().length != queryVector.size() * Float.BYTES || !key(c).equals(c.getVectorId())).toList();
        for (int start = 0; start < missing.size(); start += 64) {
            var batch = missing.subList(start, Math.min(start + 64, missing.size()));
            var vectors = embeddingService.embedBatch(batch.stream().map(DocumentChunk::getContent).toList());
            for (int i = 0; i < batch.size(); i++) {
                if (vectors.get(i).size() != queryVector.size()) throw new IllegalStateException("Embedding 维度不一致");
                upsert(batch.get(i), vectors.get(i));
            }
        }
        return chunks.stream()
                .map(chunk -> new VectorHit(chunk, cosine(queryVector, chunk.getLocalVector())))
                .filter(hit -> hit.score() > 0)
                .sorted(Comparator.comparingDouble(VectorHit::score).reversed()).limit(limit).toList();
    }

    private static double cosine(List<Float> left, byte[] vector) {
        var right = ByteBuffer.wrap(vector);
        double dot = 0, leftNorm = 0, rightNorm = 0;
        for (float a : left) {
            float b = right.getFloat();
            dot += a * b; leftNorm += a * a; rightNorm += b * b;
        }
        return leftNorm == 0 || rightNorm == 0 ? 0 : Math.max(0, dot / Math.sqrt(leftNorm * rightNorm));
    }
}
