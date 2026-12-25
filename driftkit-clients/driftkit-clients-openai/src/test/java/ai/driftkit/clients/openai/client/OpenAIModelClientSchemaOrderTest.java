package ai.driftkit.clients.openai.client;

import ai.driftkit.clients.openai.domain.ChatCompletionRequest;
import ai.driftkit.common.annotation.JsonSchemaStrict;
import ai.driftkit.common.domain.client.ModelContentMessage;
import ai.driftkit.common.domain.client.ModelTextRequest;
import ai.driftkit.common.domain.client.ResponseFormat;
import ai.driftkit.common.domain.client.Role;
import ai.driftkit.common.utils.JsonSchemaGenerator;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * Schema order and {@code pattern} on the wire. Both are opt-in: by default ({@code preserveSchemaOrder = false}, no
 * pattern set) the converted schema is byte for byte what the historic {@code Collectors.toMap} conversion produced,
 * so every existing user (we-service) sends the same requests.
 */
public class OpenAIModelClientSchemaOrderTest {

    @JsonSchemaStrict
    public static class Decision {
        public String thought;
        public Action action;
        public List<Intent> intend;
        public List<String> drop;
    }

    @JsonSchemaStrict
    public static class Action {
        public String type;
        public String place;
        public String activity;
        public int minutes;
        public String with;
        public String text;
        public String at;
    }

    @JsonSchemaStrict
    public static class Intent {
        public String what;
        public String when;
        public String kind;
        public String zeta;
        public String alpha;
    }

    private static final List<String> TOP = List.of("thought", "action", "intend", "drop");
    private static final List<String> ACTION = List.of("type", "place", "activity", "minutes", "with", "text", "at");
    private static final List<String> INTENT = List.of("what", "when", "kind", "zeta", "alpha");

    private static final String RESPONSE = """
            {"id":"x","object":"chat.completion","created":1,"model":"m",
             "choices":[{"index":0,"message":{"role":"assistant","content":"{}"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private HttpServer server;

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
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    // --- default: unchanged ---

    @Test
    public void defaultConversionIsByteIdenticalToTheHistoricOne() throws IOException {
        ResponseFormat.JsonSchema schema = JsonSchemaGenerator.generateSchema(Decision.class);

        String now = mapper.writeValueAsString(OpenAIModelClient.convertModelJsonSchema(schema));
        String explicitOff = mapper.writeValueAsString(OpenAIModelClient.convertModelJsonSchema(schema, false));
        String historic = mapper.writeValueAsString(Legacy.convertModelJsonSchema(schema));

        assertEquals(historic, now);
        assertEquals(historic, explicitOff);
        assertFalse(now.contains("\"pattern\""));
    }

    @Test
    public void defaultKeepsTheHashOrderNotTheDeclaredOne() {
        // The point of the opt-in: the default order is the HashMap's, which for this class differs from the fields.
        ChatCompletionRequest.ResponseFormat.JsonSchema wire =
                OpenAIModelClient.convertModelJsonSchema(JsonSchemaGenerator.generateSchema(Decision.class));
        List<String> keys = new ArrayList<>(wire.getSchema().getProperties().keySet());
        assertTrue(wire.getSchema().getProperties() instanceof HashMap);
        assertNotEquals(TOP, keys);
        assertEquals(keys, wire.getSchema().getRequired());
    }

    @Test
    public void defaultClientSendsTheHistoricSchemaOnTheWire() throws IOException {
        ResponseFormat.JsonSchema schema = JsonSchemaGenerator.generateSchema(Decision.class);
        JsonNode body = send(client(false), schema);

        JsonNode expected = mapper.valueToTree(Legacy.convertModelJsonSchema(schema));
        assertEquals(mapper.writeValueAsString(expected), mapper.writeValueAsString(body.at("/response_format/json_schema")));
    }

    @Test
    public void schemaPropertyWithoutPatternSerializesAsBefore() throws IOException {
        ResponseFormat.SchemaProperty p = new ResponseFormat.SchemaProperty("string", "d", null, null, null, null, null);
        String json = mapper.writeValueAsString(p);
        assertFalse(json.contains("pattern"));
        assertEquals("{\"type\":\"string\",\"description\":\"d\",\"enum\":null,\"properties\":null,\"required\":null,"
                + "\"items\":null,\"additionalProperties\":null}", json);
    }

    // --- opt-in ---

    @Test
    public void optInKeepsDeclaredOrderOfPropertiesAndRequiredAtEveryLevel() {
        ChatCompletionRequest.ResponseFormat.JsonSchema wire =
                OpenAIModelClient.convertModelJsonSchema(JsonSchemaGenerator.generateSchema(Decision.class), true);

        ChatCompletionRequest.ResponseFormat.SchemaDefinition top = wire.getSchema();
        assertEquals(TOP, new ArrayList<>(top.getProperties().keySet()));
        assertEquals(TOP, top.getRequired());

        ChatCompletionRequest.ResponseFormat.Property action = top.getProperties().get("action");
        assertEquals(ACTION, new ArrayList<>(action.getProperties().keySet()));
        assertEquals(ACTION, action.getRequired());

        ChatCompletionRequest.ResponseFormat.Property intent = top.getProperties().get("intend").getItems();
        assertEquals(INTENT, new ArrayList<>(intent.getProperties().keySet()));
        assertEquals(INTENT, intent.getRequired());
    }

    @Test
    public void optInClientSendsDeclaredOrderOnTheWire() throws IOException {
        JsonNode body = send(client(true), JsonSchemaGenerator.generateSchema(Decision.class));
        JsonNode schema = body.at("/response_format/json_schema/schema");

        assertEquals(TOP, fieldNames(schema.get("properties")));
        assertEquals(TOP, texts(schema.get("required")));
        assertEquals(ACTION, fieldNames(schema.at("/properties/action/properties")));
        assertEquals(ACTION, texts(schema.at("/properties/action/required")));
        assertEquals(INTENT, fieldNames(schema.at("/properties/intend/items/properties")));
        assertEquals(INTENT, texts(schema.at("/properties/intend/items/required")));
    }

    @Test
    public void patternGoesOnTheWireOnlyWhereSet() throws IOException {
        ResponseFormat.JsonSchema schema = JsonSchemaGenerator.generateSchema(Decision.class);
        String regex = "^([А-Яа-яЁё0-9 .,!?]|\\n|Short Talk)*$";
        schema.getProperties().get("thought").setPattern(regex);
        schema.getProperties().get("action").getProperties().get("text").setPattern(regex);

        for (boolean preserve : new boolean[]{false, true}) {
            JsonNode body = send(client(preserve), schema);
            JsonNode s = body.at("/response_format/json_schema/schema");
            assertEquals(regex, s.at("/properties/thought/pattern").asText());
            assertEquals(regex, s.at("/properties/action/properties/text/pattern").asText());
            assertTrue(s.at("/properties/action/properties/place/pattern").isMissingNode());
            assertTrue(s.at("/properties/intend/items/properties/what/pattern").isMissingNode());
        }
    }

    // --- helpers ---

    private OpenAIModelClient client(boolean preserveSchemaOrder) {
        VaultConfig config = new VaultConfig();
        config.setApiKey("test-key");
        config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        config.setPreserveSchemaOrder(preserveSchemaOrder);
        OpenAIModelClient client = new OpenAIModelClient();
        client.init(config);
        return client;
    }

    private JsonNode send(OpenAIModelClient client, ResponseFormat.JsonSchema schema) throws IOException {
        ModelTextRequest request = ModelTextRequest.builder()
                .model("qwen4:35b-a3b-mtp1-q4_K_M")
                .temperature(0.6)
                .responseFormat(new ResponseFormat(ResponseFormat.ResponseType.JSON_SCHEMA, schema))
                .messages(List.of(ModelContentMessage.create(Role.user, "hi")))
                .build();
        client.textToText(request);
        return mapper.readTree(lastBody.get());
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> out = new ArrayList<>();
        node.fieldNames().forEachRemaining(out::add);
        return out;
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    /** The conversion as it was before the opt-in (copied verbatim, minus the new pattern copy). */
    private static final class Legacy {
        static ChatCompletionRequest.ResponseFormat.JsonSchema convertModelJsonSchema(ResponseFormat.JsonSchema schemaA) {
            Map<String, ChatCompletionRequest.ResponseFormat.Property> properties = schemaA.getProperties().entrySet()
                    .stream().collect(Collectors.toMap(Map.Entry::getKey, e -> convertSchemaProperty(e.getValue())));
            ChatCompletionRequest.ResponseFormat.SchemaDefinition def = new ChatCompletionRequest.ResponseFormat
                    .SchemaDefinition(schemaA.getType(), properties, new ArrayList<>(properties.keySet()));
            def.setAdditionalProperties(schemaA.getAdditionalProperties());
            ChatCompletionRequest.ResponseFormat.JsonSchema result =
                    new ChatCompletionRequest.ResponseFormat.JsonSchema(schemaA.getTitle(), def);
            if (schemaA.getStrict() != null && schemaA.getStrict()) {
                result.setStrict(true);
            }
            return result;
        }

        static ChatCompletionRequest.ResponseFormat.Property convertSchemaProperty(ResponseFormat.SchemaProperty property) {
            if (property == null) {
                return null;
            }
            Map<String, ChatCompletionRequest.ResponseFormat.Property> nested = null;
            if (property.getProperties() != null) {
                nested = property.getProperties().entrySet().stream()
                        .collect(Collectors.toMap(Map.Entry::getKey, e -> convertSchemaProperty(e.getValue())));
            }
            ChatCompletionRequest.ResponseFormat.Property items = null;
            if (property.getItems() != null) {
                items = convertSchemaProperty(property.getItems());
            }
            ChatCompletionRequest.ResponseFormat.Property result = new ChatCompletionRequest.ResponseFormat.Property(
                    property.getType(), property.getDescription(), property.getEnumValues());
            if (nested != null) {
                result.setProperties(nested);
                result.setRequired(new ArrayList<>(nested.keySet()));
            } else if (property.getRequired() != null) {
                result.setRequired(property.getRequired());
            }
            if (items != null) {
                result.setItems(items);
            }
            if ("object".equals(property.getType())) {
                result.setAdditionalProperties(property.getAdditionalProperties() != null
                        ? property.getAdditionalProperties() : false);
            } else if (property.getAdditionalProperties() != null) {
                result.setAdditionalProperties(property.getAdditionalProperties());
            }
            return result;
        }
    }
}
