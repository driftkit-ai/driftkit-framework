package ai.driftkit.workflow.engine.agent.loop;

import ai.driftkit.common.domain.client.ModelTextRequest;
import ai.driftkit.common.tools.ToolRegistry;
import ai.driftkit.workflow.engine.agent.LLMAgent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code requestMaxTokens} must reach every model call of the agentic loop — the first run and the resume after
 * an approval — not only the single-shot path.
 */
class AgenticRequestMaxTokensTest {

    private static LLMAgent agent(MockModelClient client, Integer requestMaxTokens) {
        ToolRegistry registry = new ToolRegistry();
        registry.registerClass(new HitlAgenticStepExampleTest.RefundTools());
        return LLMAgent.builder()
                .name("refund-agent")
                .modelClient(client)
                .toolRegistry(registry)
                .requestMaxTokens(requestMaxTokens)
                .build();
    }

    private static AgenticOptions approvalOptions() {
        return AgenticOptions.builder()
                .hooks(List.of(HitlAgenticStepExampleTest.APPROVAL_GATE))
                .build();
    }

    private static void scriptRefund(MockModelClient client) {
        client.enqueueToolCalls("verifying order",
                MockModelClient.toolCall("c1", "lookupOrder", Map.of("orderId", "A-42")));
        client.enqueueToolCalls("issuing refund",
                MockModelClient.toolCall("c2", "refundOrder", Map.of("orderId", "A-42")));
        client.enqueueText("Refund for order A-42 has been issued.");
    }

    @Test
    void everyAgenticCallCarriesTheLimitIncludingAfterResume() {
        MockModelClient client = new MockModelClient();
        scriptRefund(client);
        LLMAgent agent = agent(client, 777);

        AgentLoopResult firstRun = agent.executeAgentic("Refund order A-42", Map.of(), approvalOptions());
        assertTrue(firstRun.isSuspended());
        int callsBeforeResume = client.requests.size();
        assertTrue(callsBeforeResume >= 1);

        AgentLoopResult resumed = agent.resumeAgentic(firstRun.getState(),
                ApprovalDecision.approve(), approvalOptions());
        assertEquals(StopReason.END_TURN, resumed.getStopReason());
        assertTrue(client.requests.size() > callsBeforeResume, "resume must call the model again");

        for (ModelTextRequest request : client.requests) {
            assertEquals(777, request.getMaxTokens(), "every agentic model call must carry requestMaxTokens");
        }
    }

    @Test
    void withoutTheLimitNothingIsSent() {
        MockModelClient client = new MockModelClient();
        scriptRefund(client);
        LLMAgent agent = agent(client, null);

        AgentLoopResult firstRun = agent.executeAgentic("Refund order A-42", Map.of(), approvalOptions());
        agent.resumeAgentic(firstRun.getState(), ApprovalDecision.approve(), approvalOptions());

        assertFalse(client.requests.isEmpty());
        for (ModelTextRequest request : client.requests) {
            assertNull(request.getMaxTokens(), "no requestMaxTokens — the client's own limit applies");
        }
    }
}
