package ai.driftkit.clients.openai.client;

import ai.driftkit.common.domain.client.ModelContentMessage;
import ai.driftkit.common.domain.client.ModelTextRequest;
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

/**
 * Per-request {@code max_tokens} is opt-in: set on the request — it goes on the wire; not set — the body is as
 * before (the client's configured limit, absent by default).
 */
public class OpenAIModelClientMaxTokensTest {

    private static final String RESPONSE = """
            {"id":"x","object":"chat.completion","created":1,"model":"m",
             "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"length"}],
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

    private JsonNode send(Integer maxTokens) throws IOException {
        ModelTextRequest request = ModelTextRequest.builder()
                .model("qwen4:35b-a3b-mtp1-q4_K_M")
                .temperature(0.6)
                .maxTokens(maxTokens)
                .messages(List.of(ModelContentMessage.create(Role.user, "hi")))
                .build();
        String finish = client.textToText(request).getChoices().get(0).getFinishReason();
        assertEquals("length", finish);
        return mapper.readTree(lastBody.get());
    }

    @Test
    public void requestLimitGoesOnTheWire() throws IOException {
        assertEquals(700, send(700).get("max_tokens").asInt());
    }

    @Test
    public void noRequestLimitKeepsTheBodyAsBefore() throws IOException {
        assertFalse(send(null).has("max_tokens"));
    }
}
