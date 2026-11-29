package ai.driftkit.clients.seedream.client;

import ai.driftkit.common.domain.client.ModelClient;
import ai.driftkit.common.domain.client.ModelClient.ModelClientInit;
import ai.driftkit.common.domain.client.ModelContentMessage.ModelContentElement.ImageData;
import ai.driftkit.common.domain.client.ModelImageRequest;
import ai.driftkit.common.domain.client.ModelImageResponse;
import ai.driftkit.config.EtlConfig.VaultConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * ByteDance Seedream over the Ark images API ({@code POST {baseUrl}/api/v3/images/generations}),
 * BytePlus ModelArk by default. Text-to-image and multi-reference generation: references from
 * {@link ModelImageRequest#getReferenceImages()} are sent as base64 data URIs in prompt order.
 * <p>
 * One HTTP call returns one image, so {@code n > 1} is served by n sequential calls; a failed call
 * fails the whole request with {@link SeedreamApiException} carrying the provider error code
 * (safety refusals included) — no partial results, no silent drops.
 */
@Slf4j
public class SeedreamModelClient extends ModelClient implements ModelClientInit {

    public static final String DEFAULT_BASE_URL = "https://ark.ap-southeast.bytepluses.com";
    public static final String DEFAULT_MODEL = "dola-seedream-5-5-261028";
    /** Provider limit on reference images per call (Seedream 4.5 – 5.5). */
    public static final int MAX_REFERENCES = 10;
    private static final String PATH = "/api/v3/images/generations";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private VaultConfig config;
    private HttpClient http;
    private Duration readTimeout;

    @Override
    public ModelClient init(VaultConfig config) {
        if (config.getApiKey() == null || config.getApiKey().isBlank()) {
            throw new IllegalArgumentException("Seedream vault entry '" + config.getName() + "' has no apiKey");
        }
        this.config = config;
        int connect = config.getConnectTimeout() != null ? config.getConnectTimeout() : 30;
        int read = config.getReadTimeout() != null ? config.getReadTimeout() : 300;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(connect)).build();
        this.readTimeout = Duration.ofSeconds(read);
        return this;
    }

    @Override
    public Set<Capability> getCapabilities() {
        return Set.of(Capability.TEXT_TO_IMAGE);
    }

    @Override
    public ModelImageResponse textToImage(ModelImageRequest request) {
        super.textToImage(request);
        List<ImageData> refs = request.getReferenceImages() == null ? List.of() : request.getReferenceImages();
        if (refs.size() > MAX_REFERENCES) {
            throw new IllegalArgumentException("Seedream accepts at most " + MAX_REFERENCES
                    + " reference images, got " + refs.size());
        }
        String model = firstNonBlank(request.getModel(), config.getImageModel(), DEFAULT_MODEL);
        String body = buildBody(model, request, refs);
        int n = request.getN() == null || request.getN() < 1 ? 1 : request.getN();

        List<ImageData> images = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            images.add(callOnce(model, body));
        }
        return ModelImageResponse.builder()
                .createdTime(System.currentTimeMillis())
                .model(model)
                .bytes(images)
                .build();
    }

    String buildBody(String model, ModelImageRequest request, List<ImageData> refs) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("model", model);
        root.put("prompt", request.getPrompt());
        if (!refs.isEmpty()) {
            ArrayNode arr = root.putArray("image");
            for (ImageData ref : refs) {
                arr.add(dataUri(ref));
            }
        }
        String size = firstNonBlank(request.getSize(), config.getImageSize(), "2K");
        root.put("size", size);
        root.put("response_format", "b64_json");
        root.put("output_format", "png");
        root.put("watermark", false);
        if (request.getSeed() != null) {
            root.put("seed", request.getSeed());
        }
        return root.toString();
    }

    private ImageData callOnce(String model, String body) {
        String base = firstNonBlank(config.getBaseUrl(), DEFAULT_BASE_URL);
        HttpRequest req = HttpRequest.newBuilder(URI.create(stripSlash(base) + PATH))
                .timeout(readTimeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + config.getApiKey())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SeedreamApiException(-1, "interrupted", e.getMessage());
        } catch (Exception e) {
            throw new SeedreamApiException(-1, "transport", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return parse(resp.statusCode(), resp.body());
    }

    static ImageData parse(int status, String body) {
        JsonNode root;
        try {
            root = MAPPER.readTree(body);
        } catch (Exception e) {
            throw new SeedreamApiException(status, "bad_response", truncate(body));
        }
        JsonNode err = root.path("error");
        if (status / 100 != 2 || !err.isMissingNode() && !err.isNull()) {
            throw new SeedreamApiException(status, err.path("code").asText("http_" + status),
                    err.path("message").asText(truncate(body)));
        }
        for (JsonNode item : root.path("data")) {
            JsonNode itemErr = item.path("error");
            if (!itemErr.isMissingNode() && !itemErr.isNull()) {
                throw new SeedreamApiException(status, itemErr.path("code").asText("item_error"),
                        itemErr.path("message").asText(""));
            }
            String b64 = item.path("b64_json").asText(null);
            if (b64 != null && !b64.isEmpty()) {
                return new ImageData(Base64.getDecoder().decode(b64), "image/png");
            }
        }
        throw new SeedreamApiException(status, "empty", "no image in response");
    }

    private static String dataUri(ImageData ref) {
        String mime = ref.getMimeType() == null ? "image/png" : ref.getMimeType().toLowerCase(Locale.ROOT);
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(ref.getImage());
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static String stripSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String truncate(String s) {
        return s == null ? "" : s.length() > 500 ? s.substring(0, 500) : s;
    }

    /** Provider-level failure; {@link #getCode()} is Ark's error code (e.g. a sensitive-content refusal). */
    @Getter
    public static class SeedreamApiException extends RuntimeException {
        private final int status;
        private final String code;

        public SeedreamApiException(int status, String code, String message) {
            super("Seedream " + status + " " + code + ": " + message);
            this.status = status;
            this.code = code;
        }

        /** Ark reports content-policy refusals with codes containing "Sensitive". */
        public boolean isSafetyRefusal() {
            return code != null && code.toLowerCase(Locale.ROOT).contains("sensitive");
        }
    }
}
