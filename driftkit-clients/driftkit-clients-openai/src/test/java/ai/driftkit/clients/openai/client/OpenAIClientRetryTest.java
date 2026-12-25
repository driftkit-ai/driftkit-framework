package ai.driftkit.clients.openai.client;

import ai.driftkit.common.domain.client.ModelContentMessage;
import ai.driftkit.common.domain.client.ModelTextRequest;
import ai.driftkit.common.domain.client.Role;
import ai.driftkit.config.EtlConfig.VaultConfig;
import com.sun.net.httpserver.HttpServer;
import feign.Retryer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

/**
 * Retries of the Feign client on IO errors come from {@code VaultConfig.retryMaxAttempts}; by default there are none
 * (Feign's own default was 5 attempts, so a caller's retry policy multiplied it).
 */
public class OpenAIClientRetryTest {

    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;

    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            try {
                Thread.sleep(1500); // longer than the 1 s read timeout below
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
            try {
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            } catch (IOException clientGone) {
                // client already timed out
            }
        });
        server.start();
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    @Test
    public void readTimeoutIsNotRetriedByDefault() {
        callExpectingTimeout(null);
        assertEquals(1, requests.get());
    }

    @Test
    public void retryMaxAttemptsIsHonoured() {
        callExpectingTimeout(3);
        assertEquals(3, requests.get());
    }

    @Test
    public void retryerMapping() {
        assertSame(Retryer.NEVER_RETRY, OpenAIClientFactory.retryer(null));
        assertSame(Retryer.NEVER_RETRY, OpenAIClientFactory.retryer(1));
        assertEquals(Retryer.Default.class, OpenAIClientFactory.retryer(2).getClass());
    }

    private void callExpectingTimeout(Integer retryMaxAttempts) {
        VaultConfig config = new VaultConfig();
        config.setApiKey("test-key");
        config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        config.setReadTimeout(1);
        config.setConnectTimeout(1);
        config.setRetryMaxAttempts(retryMaxAttempts);
        OpenAIModelClient client = new OpenAIModelClient();
        client.init(config);
        try {
            client.textToText(ModelTextRequest.builder()
                    .model("qwen4:35b-a3b-mtp1-q4_K_M")
                    .messages(List.of(ModelContentMessage.create(Role.user, "hi")))
                    .build());
            fail("expected a timeout");
        } catch (RuntimeException expected) {
            // read timeout
        }
    }
}
