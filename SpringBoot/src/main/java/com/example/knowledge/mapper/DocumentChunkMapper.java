package com.example.knowledge.mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.knowledge.entity.DocumentChunk;
import org.apache.ibatis.annotations.Mapper;
@Mapper public interface DocumentChunkMapper extends BaseMapper<DocumentChunk> {
    @org.apache.ibatis.annotations.Update("""
            UPDATE document_chunk SET local_vector=#{vector}, vector_id=#{key}
            WHERE id=#{id} AND knowledge_base_id=#{kb}
            """)
    int saveVector(Long id, Long kb, String key, byte[] vector);
}

