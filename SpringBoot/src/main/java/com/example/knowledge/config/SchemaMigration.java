package com.example.knowledge.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;
import javax.sql.DataSource;

/** Additive upgrades preserve existing installations and their documents. */
@Component
@DependsOn("productionConfiguration")
public class SchemaMigration implements InitializingBean {
    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    public SchemaMigration(DataSource dataSource, JdbcTemplate jdbc) { this.dataSource = dataSource; this.jdbc = jdbc; }
    @Override public void afterPropertiesSet() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
        addColumn("sys_user", "token_version", "INT NOT NULL DEFAULT 0");
        addColumn("chat_message", "mode", "VARCHAR(32)");
        addColumn("chat_message", "model", "VARCHAR(255)");
        addColumn("chat_message", "citations_json", "LONGTEXT");
        addColumn("chat_message", "feedback", "VARCHAR(20)");
        addColumn("chat_message", "feedback_reason", "VARCHAR(200)");
        addColumn("chat_message", "feedback_status", "VARCHAR(20)");
        addColumn("chat_message", "retrieval_json", "LONGTEXT");
        addColumn("document", "summary_mode", "VARCHAR(32)");
        addColumn("document", "version_root_id", "BIGINT");
        addColumn("document", "previous_version_id", "BIGINT");
        addColumn("document", "version_number", "INT NOT NULL DEFAULT 1");
        addColumn("document", "deleted_at", "TIMESTAMP");
        addColumn("document", "deleted_status", "VARCHAR(20)");
        addColumn("document_chunk", "local_vector", "LONGBLOB");
        addColumn("document", "web_content_hash", "VARCHAR(64)");
        addColumn("document", "web_title", "VARCHAR(200)");
        addColumn("knowledge_base", "shared", "BOOLEAN NOT NULL DEFAULT FALSE");
        addColumn("knowledge_content", "version", "INT NOT NULL DEFAULT 1");
        // Earlier imports moved the link before indexing. Preserve the candidate's metadata for a retry.
        var broken = jdbc.queryForList("""
            SELECT w.id,w.document_id,w.content_hash,w.title,live.id AS live_id,
                   live.web_content_hash AS live_hash,live.web_title AS live_title,live.file_name
            FROM web_source w JOIN document candidate ON candidate.id=w.document_id
            JOIN document live ON live.knowledge_base_id=w.knowledge_base_id AND live.status='SUCCESS'
              AND COALESCE(live.version_root_id,live.id)=candidate.version_root_id
            WHERE candidate.knowledge_base_id=w.knowledge_base_id
              AND candidate.status NOT IN ('SUCCESS','ARCHIVED')
            """);
        for (var row : broken) {
            jdbc.update("UPDATE document SET web_content_hash=?,web_title=? WHERE id=?",
                    row.get("content_hash"), row.get("title"), row.get("document_id"));
            String name = row.get("file_name").toString().replaceFirst("(?i)\\.txt$", "");
            jdbc.update("UPDATE web_source SET document_id=?,content_hash=?,title=? WHERE id=? AND document_id=?",
                    row.get("live_id"), java.util.Objects.toString(row.get("live_hash"), ""),
                    java.util.Objects.toString(row.get("live_title"), name.substring(0, Math.min(180, name.length()))),
                    row.get("id"), row.get("document_id"));
        }
        jdbc.update("""
            UPDATE web_source SET document_id = COALESCE((
                SELECT MIN(live.id) FROM document old_doc JOIN document live
                  ON live.knowledge_base_id = old_doc.knowledge_base_id
                 AND COALESCE(live.version_root_id, live.id) = COALESCE(old_doc.version_root_id, old_doc.id)
                 AND live.status = 'SUCCESS'
                WHERE old_doc.id = web_source.document_id AND old_doc.knowledge_base_id = web_source.knowledge_base_id
                HAVING COUNT(*) = 1
            ), document_id)
            WHERE EXISTS (SELECT 1 FROM document archived WHERE archived.id = web_source.document_id
                          AND archived.status = 'ARCHIVED')
            """);
    }
    private void addColumn(String table, String column, String definition) throws Exception {
        try (var connection = dataSource.getConnection(); var columns = connection.getMetaData().getColumns(connection.getCatalog(), null, table, column)) {
            if (!columns.next()) jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        }
    }
}
