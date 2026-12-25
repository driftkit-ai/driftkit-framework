package ai.driftkit.workflow.engine.agent;

import ai.driftkit.common.domain.client.ModelClient;
import ai.driftkit.common.domain.client.ModelMessage;
import ai.driftkit.common.domain.client.ModelTextRequest;
import ai.driftkit.common.domain.client.ModelTextResponse;
import ai.driftkit.common.domain.client.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Structured extraction from media: 0.1 by default (legacy behaviour, unchanged for existing users); with the
 * {@code mediaUsesAgentTemperature} opt-in the agent's temperature, 0.1 only when the agent has none.
 */
class LLMAgentMediaTemperatureTest {

    public static class Answer {
        public String summary;
    }

    private ModelClient modelClient;

    @BeforeEach
    void setUp() {
        modelClient = mock(ModelClient.class);
        ModelTextResponse response = ModelTextResponse.builder()
                .choices(List.of(ModelTextResponse.ResponseMessage.builder()
                        .message(ModelMessage.builder().role(Role.assistant).content("{\"summary\":\"room\"}").build())
                        .build()))
                .build();
        when(modelClient.imageToText(any(ModelTextRequest.class))).thenReturn(response);
        when(modelClient.textToText(any(ModelTextRequest.class))).thenReturn(response);
    }

    @Test
    void defaultKeepsLegacyLowTemperatureEvenWhenAgentHasOne() {
        LLMAgent agent = LLMAgent.builder().modelClient(modelClient).systemMessage("look").temperature(0.8).build();

        Answer answer = agent.executeStructuredWithImage("what do you see", new byte[]{1, 2, 3}, Answer.class)
                .getStructuredData();

        assertEquals("room", answer.summary);
        assertEquals(0.1, sentRequest().getTemperature(), 1e-9);
    }

    @Test
    void optInUsesAgentTemperature() {
        LLMAgent agent = LLMAgent.builder().modelClient(modelClient).systemMessage("look").temperature(0.8)
                .mediaUsesAgentTemperature(true).build();

        agent.executeStructuredWithImage("what do you see", new byte[]{1, 2, 3}, Answer.class);

        assertEquals(0.8, sentRequest().getTemperature(), 1e-9);
    }

    @Test
    void optInWithoutAgentTemperatureFallsBackToLow() {
        LLMAgent agent = LLMAgent.builder().modelClient(modelClient).systemMessage("look")
                .mediaUsesAgentTemperature(true).build();

        agent.executeStructuredWithImage("what do you see", new byte[]{1, 2, 3}, Answer.class);

        assertEquals(0.1, sentRequest().getTemperature(), 1e-9);
    }

    private ModelTextRequest sentRequest() {
        ArgumentCaptor<ModelTextRequest> captor = ArgumentCaptor.forClass(ModelTextRequest.class);
        boolean viaImage = mockingDetails(modelClient).getInvocations().stream()
                .anyMatch(i -> i.getMethod().getName().equals("imageToText"));
        if (viaImage) {
            verify(modelClient, atLeastOnce()).imageToText(captor.capture());
        } else {
            verify(modelClient, atLeastOnce()).textToText(captor.capture());
        }
        return captor.getValue();
    }
}
