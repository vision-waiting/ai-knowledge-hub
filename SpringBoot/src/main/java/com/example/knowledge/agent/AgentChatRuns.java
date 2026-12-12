package com.example.knowledge.agent;

import com.example.knowledge.common.BusinessException;
import com.example.knowledge.common.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class AgentChatRuns {
    public record Run(String fingerprint, long sessionId, String state, Long messageId) {}
    private final JdbcTemplate jdbc;
    public AgentChatRuns(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public String fingerprint(Long kb, Long originalSession, String question) {
        try {
            byte[] bytes = (kb + "/" + originalSession + "/" + question.strip()).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public void create(long user, UUID id, long session, String fingerprint) {
        jdbc.update("INSERT INTO agent_chat_run(user_id, request_id, session_id, fingerprint, state) VALUES(?,?,?,?,'RUNNING')",
                user, id.toString(), session, fingerprint);
    }

    public Run get(long user, UUID id) {
        // A crashed worker may leave a row running beyond the outer SSE deadline.
        jdbc.update("UPDATE agent_chat_run SET state='INTERRUPTED' WHERE user_id=? AND request_id=? AND state='RUNNING' AND created_at<?",
                user, id.toString(), Timestamp.from(Instant.now().minusMillis(PythonAgents.QA_BUDGET_MS + 60_000)));
        return jdbc.query("SELECT fingerprint, session_id, state, message_id FROM agent_chat_run WHERE user_id=? AND request_id=?",
                (rs, i) -> new Run(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getObject(4, Long.class)),
                user, id.toString()).stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    public void complete(long user, UUID id, long messageId) {
        int changed = jdbc.update("UPDATE agent_chat_run SET state='SUCCEEDED', message_id=? WHERE user_id=? AND request_id=? AND state='RUNNING'",
                messageId, user, id.toString());
        if (changed != 1) throw new BusinessException(ErrorCode.CONFLICT, "Agent 任务已结束");
    }

    public void fail(long user, UUID id, boolean cancelled) {
        jdbc.update("UPDATE agent_chat_run SET state=? WHERE user_id=? AND request_id=? AND state='RUNNING'",
                cancelled ? "CANCELLED" : "FAILED", user, id.toString());
    }
}
