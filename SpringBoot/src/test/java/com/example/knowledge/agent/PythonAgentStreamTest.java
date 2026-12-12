package com.example.knowledge.agent;

import com.example.knowledge.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.io.BufferedReader;
import java.io.StringReader;
import static org.junit.jupiter.api.Assertions.*;

class PythonAgentStreamTest {
    private final PythonAgents client = new PythonAgents("", new ObjectMapper());
    private static final String RESULT = "{\"runId\":\"one\",\"seq\":0,\"type\":\"result\",\"payload\":{\"model\":\"local\"}}\n";

    @AfterEach void close() { client.close(); }

    @Test void exhaustedQueueBudgetStopsBeforeRetrieval() {
        assertThrows(BusinessException.class, () -> client.answer("one", "question", "query", java.util.List.of(),
                query -> fail("expired requests must not start retrieval"), () -> false, ignored -> {}, System.nanoTime() - 1));
    }

    @Test void resultWithoutDoneCannotBeCommitted() {
        assertThrows(BusinessException.class, () -> read(RESULT));
    }

    @Test void terminalMustBelongToTheSameRunAndFollowInSequence() {
        assertThrows(BusinessException.class, () -> read(RESULT + "{\"runId\":\"other\",\"seq\":1,\"type\":\"done\"}"));
        assertThrows(BusinessException.class, () -> read(RESULT + "{\"runId\":\"one\",\"seq\":2,\"type\":\"done\"}"));
    }

    private void read(String wire) throws Exception {
        client.readFrames(new BufferedReader(new StringReader(wire)), "one", () -> {});
    }
}
