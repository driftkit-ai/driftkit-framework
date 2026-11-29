package ai.driftkit.clients.claude.client;

import ai.driftkit.clients.claude.domain.ClaudeMessageRequest;
import ai.driftkit.clients.claude.domain.ClaudeOutputConfig;
import ai.driftkit.clients.claude.domain.ClaudeOutputFormat;
import ai.driftkit.common.domain.client.ModelTextRequest.ReasoningEffort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Turning thinking off and setting effort has a different wire form per Claude generation;
 * a wrong one is a 400 (e.g. {@code disabled} on Sonnet 5.5, effort on Haiku 4.5).
 */
class ClaudeReasoningTest {

    @ParameterizedTest
    @CsvSource({
            // model,                        thinking type (or -), effort (or -)
            "claude-sonnet-5-5,              between_tools, -",
            "claude-sonnet-6,                between_tools, -",
            "claude-sonnet-5,                disabled,      -",
            "claude-sonnet-4-6,              disabled,      -",
            "claude-opus-4-8,                disabled,      -",
            "claude-opus-5,                  disabled,      -",
            "claude-haiku-5-5,               disabled,      -",
            "claude-opus-5-5,                -,             low",
            "claude-fable-5-1,               -,             low",
            "claude-mythos-5-1,              -,             low",
            "claude-sonnet-4-5-20250929,     -,             -",
            "claude-haiku-4-5,               -,             -",
            "claude-3-5-haiku-20241022,      -,             -",
    })
    void thinkingOff(String model, String thinking, String effort) {
        ClaudeReasoning.Settings s = ClaudeReasoning.settingsFor(model, ReasoningEffort.none);
        assertEquals("-".equals(thinking) ? null : thinking,
                s.thinking() == null ? null : s.thinking().get("type"), model);
        assertEquals("-".equals(effort) ? null : effort, s.effort(), model);
    }

    @ParameterizedTest
    @CsvSource({
            "claude-sonnet-4-6,          low",
            "claude-sonnet-5-5,          low",
            "claude-opus-4-5-20251101,   low",
            "claude-sonnet-4-5-20250929, -",
            "claude-haiku-4-5,           -",
    })
    void effortOnlyWhereSupported(String model, String effort) {
        ClaudeReasoning.Settings s = ClaudeReasoning.settingsFor(model, ReasoningEffort.low);
        assertEquals("-".equals(effort) ? null : effort, s.effort(), model);
        assertNull(s.thinking(), model);
    }

    @Test
    void noExplicitEffortSendsNothing() {
        assertSame(ClaudeReasoning.Settings.NONE, ClaudeReasoning.settingsFor("claude-sonnet-5-5", null));
    }

    @Test
    void dynamicIsAdaptiveOnNewModelsOnly() {
        assertEquals("adaptive",
                ClaudeReasoning.settingsFor("claude-sonnet-4-6", ReasoningEffort.dynamic).thinking().get("type"));
        assertSame(ClaudeReasoning.Settings.NONE,
                ClaudeReasoning.settingsFor("claude-sonnet-4-5-20250929", ReasoningEffort.dynamic));
    }

    @Test
    @SuppressWarnings("unchecked")
    void structuredOutputGoesToOutputConfigNotDeprecatedOutputFormat() throws Exception {
        ClaudeMessageRequest request = ClaudeMessageRequest.builder()
                .model("claude-sonnet-5-5")
                .outputConfig(ClaudeOutputConfig.builder()
                        .format(ClaudeOutputFormat.builder().type("json_schema").build())
                        .build())
                .thinking(ClaudeReasoning.THINKING_OFF_BETWEEN_TOOLS)
                .build();

        JsonNode json = new ObjectMapper().valueToTree(request);
        assertFalse(json.has("output_format"), json.toString());
        assertEquals("json_schema", json.at("/output_config/format/type").asText());
        assertTrue(json.at("/output_config/effort").isMissingNode(), "effort not sent unless set");
        assertEquals("between_tools", json.at("/thinking/type").asText());
    }
}
