package ai.driftkit.clients.openai.client;

import ai.driftkit.common.domain.client.ModelContentMessage;
import ai.driftkit.common.domain.client.ModelTextRequest;
import ai.driftkit.common.domain.client.ModelTextRequest.ReasoningEffort;
import ai.driftkit.common.domain.client.Role;
import ai.driftkit.config.EtlConfig.VaultConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Checks the JSON body that actually goes over the wire for {@code reasoning_effort}:
 * passed through as-is for OpenAI-compatible (non OpenAI-reasoning) models, unchanged mapping for o* / gpt-5.
 */
public class OpenAIModelClientReasoningEffortTest {

    private static final String RESPONSE = """
            {"id":"x","object":"chat.completion","created":1,"model":"m",
             "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private HttpServer server;
    private OpenAIModelClient client;

    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = RESPONSE.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        VaultConfig config = new VaultConfig();
        config.setApiKey("test-key");
        config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        client = new OpenAIModelClient();
        client.init(config);
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    private JsonNode send(String model, ReasoningEffort effort) throws IOException {
        ModelTextRequest request = ModelTextRequest.builder()
                .model(model)
                .temperature(0.8)
                .reasoningEffort(effort)
                .messages(List.of(ModelContentMessage.create(Role.user, "hi")))
                .build();
        client.textToText(request);
        return mapper.readTree(lastBody.get());
    }

    @Test
    public void qwenWithNonePassesThroughAndKeepsTemperature() throws IOException {
        JsonNode body = send("qwen4:35b-a3b-mtp1-q4_K_M", ReasoningEffort.none);

        assertEquals("none", body.get("reasoning_effort").asText());
        assertEquals(0.8, body.get("temperature").asDouble(), 1e-9);
        // Feign's JacksonEncoder pretty-prints, so compare on the compact form of the same body.
        assertTrue(mapper.writeValueAsString(body).contains("\"reasoning_effort\":\"none\""));
    }

    @Test
    public void nonReasoningModelWithoutEffortSendsNoField() throws IOException {
        JsonNode body = send("qwen4:35b-a3b-mtp1-q4_K_M", null);

        assertFalse(body.has("reasoning_effort"));
        assertEquals(0.8, body.get("temperature").asDouble(), 1e-9);
    }

    @Test
    public void openAiReasoningModelKeepsLegacyMapping() throws IOException {
        JsonNode body = send("o3-mini", ReasoningEffort.none);

        assertEquals("minimal", body.get("reasoning_effort").asText());
        assertFalse(body.has("temperature"));
    }

    @Test
    public void gpt5DefaultsToMedium() throws IOException {
        JsonNode body = send("gpt-5-mini", null);

        assertEquals("medium", body.get("reasoning_effort").asText());
        assertFalse(body.has("temperature"));
    }
}
