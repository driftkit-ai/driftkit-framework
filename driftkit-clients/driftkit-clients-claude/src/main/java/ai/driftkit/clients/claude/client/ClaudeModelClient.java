package ai.driftkit.clients.claude.client;

import ai.driftkit.clients.claude.domain.*;
import ai.driftkit.clients.claude.domain.ClaudeMessageRequest.ToolChoice;
import ai.driftkit.clients.claude.utils.ClaudeSchemaConverter;
import ai.driftkit.clients.claude.utils.ClaudeUtils;
import ai.driftkit.common.domain.client.*;
import ai.driftkit.common.domain.client.ModelClient.ModelClientInit;
import ai.driftkit.common.domain.client.ModelContentMessage;
import ai.driftkit.common.domain.client.ModelContentMessage.ModelContentElement;
import ai.driftkit.common.domain.client.ModelMessage;
import ai.driftkit.common.domain.client.ModelTextRequest.ToolMode;
import ai.driftkit.common.domain.client.ModelTextResponse.ResponseMessage;
import ai.driftkit.common.domain.client.ModelTextResponse.Usage;
import ai.driftkit.common.domain.streaming.StreamingCallback;
import ai.driftkit.common.domain.streaming.StreamingResponse;
import ai.driftkit.common.tools.ToolCall;
import ai.driftkit.common.utils.JsonUtils;
import ai.driftkit.common.utils.ModelUtils;
import ai.driftkit.config.EtlConfig.VaultConfig;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
public class ClaudeModelClient extends ModelClient implements ModelClientInit {
    
    public static final String CLAUDE_DEFAULT = ClaudeUtils.CLAUDE_SONNET_4;

    /**
     * Models that reject the {@code temperature} parameter.
     *
     * <p>Claude 5 answers it with {@code 400 invalid_request_error}:
     * "`temperature` is deprecated for this model". The client used to send temperature
     * unconditionally, so every call to such a model failed and callers fell back to another
     * model; from the outside that looked like "the new model behaves badly" while it had
     * never answered at all.
     */
    private static final java.util.regex.Pattern TEMPERATURE_UNSUPPORTED =
            java.util.regex.Pattern.compile("^claude-(sonnet|opus|haiku|fable)-([5-9]|\\d{2,}).*");

    static boolean supportsTemperature(String model) {
        return model == null || !TEMPERATURE_UNSUPPORTED.matcher(model).matches();
    }
    public static final String CLAUDE_SMART_DEFAULT = ClaudeUtils.CLAUDE_OPUS_4;
    public static final String CLAUDE_MINI_DEFAULT = ClaudeUtils.CLAUDE_HAIKU_3_5;
    
    public static final String CLAUDE_PREFIX = ClaudeUtils.CLAUDE_PREFIX;
    public static final int MAX_TOKENS = 8192;

    // Claude content-block types (Anthropic wire format).
    private static final String BLOCK_TEXT = "text";
    private static final String BLOCK_TOOL_USE = "tool_use";
    private static final String BLOCK_TOOL_RESULT = "tool_result";

    private ClaudeApiClient client;
    private VaultConfig config;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    
    @Override
    public ModelClient init(VaultConfig config) {
        this.config = config;
        this.client = ClaudeClientFactory.createClient(
                config.getApiKey(),
                config.getBaseUrl(),
                config.getConnectTimeout(),
                config.getReadTimeout()
        );
        this.setTemperature(config.getTemperature());
        this.setModel(config.getModel());
        this.setStop(config.getStop());
        this.jsonObjectSupport = config.isJsonObject();
        return this;
    }
    
    public static ModelClient create(VaultConfig config) {
        ClaudeModelClient modelClient = new ClaudeModelClient();
        modelClient.init(config);
        return modelClient;
    }
    
    @Override
    public Set<Capability> getCapabilities() {
        return Set.of(
                Capability.TEXT_TO_TEXT,
                Capability.IMAGE_TO_TEXT,
                Capability.FUNCTION_CALLING,
                Capability.JSON_OBJECT,
                Capability.JSON_SCHEMA,
                Capability.TOOLS
                // Note: TEXT_TO_IMAGE is not supported by Claude
        );
    }

    @Override
    public boolean supportsToolMessages() {
        return true;
    }
    
    @Override
    public ModelTextResponse textToText(ModelTextRequest prompt) {
        super.textToText(prompt);
        return processPrompt(prompt);
    }
    
    @Override
    public ModelTextResponse imageToText(ModelTextRequest prompt) throws UnsupportedCapabilityException {
        super.imageToText(prompt);
        return processPrompt(prompt);
    }
    
    @Override
    public ModelImageResponse textToImage(ModelImageRequest prompt) {
        throw new UnsupportedCapabilityException("Claude does not support image generation");
    }
    
    private ModelTextResponse processPrompt(ModelTextRequest prompt) {
        String model = Optional.ofNullable(prompt.getModel())
                .orElse(Optional.ofNullable(getModel())
                .orElse(CLAUDE_DEFAULT));
        
        // Build messages
        List<ClaudeMessage> messages = new ArrayList<>();
        String systemPrompt = null;
        List<ClaudeContent> systemContentBlocks = null;
        
        for (ModelContentMessage message : prompt.getMessages()) {
            String role = message.getRole().name().toLowerCase();
            
            // Handle system messages separately
            if (message.getRole() == Role.system) {
                // Check if any content element has cache_control — if so, need array format
                boolean hasCacheControl = message.getContent().stream()
                        .anyMatch(el -> el.getCacheControl() != null);

                if (hasCacheControl) {
                    // Build as List<ClaudeContent> to preserve cache_control markers
                    List<ClaudeContent> systemContents = new ArrayList<>();
                    for (ModelContentElement element : message.getContent()) {
                        if (element.getType() == ModelTextRequest.MessageType.text) {
                            ClaudeContent cc = ClaudeContent.text(element.getText());
                            applyCacheControlFromElement(cc, element);
                            systemContents.add(cc);
                        }
                    }
                    systemPrompt = null;
                    // Tag: store system contents for later assignment after request.build()
                    // Using a thread-local to pass between method scopes cleanly
                    systemContentBlocks = systemContents;
                } else {
                    StringBuilder systemBuilder = new StringBuilder();
                    for (ModelContentElement element : message.getContent()) {
                        if (element.getType() == ModelTextRequest.MessageType.text) {
                            systemBuilder.append(element.getText());
                        }
                    }
                    systemPrompt = systemBuilder.toString();
                    systemContentBlocks = null;
                }
                continue;
            }

            // Convert content elements to Claude content blocks
            List<ClaudeContent> contents = new ArrayList<>();

            for (ModelContentElement element : message.getContent()) {
                switch (element.getType()) {
                    case text:
                        ClaudeContent textContent = ClaudeContent.text(element.getText());
                        applyCacheControlFromElement(textContent, element);
                        contents.add(textContent);
                        break;
                    case image:
                        if (element.getImage() != null) {
                            ClaudeContent imgContent = ClaudeContent.image(
                                    ClaudeUtils.bytesToBase64(element.getImage().getImage()),
                                    element.getImage().getMimeType()
                            );
                            applyCacheControlFromElement(imgContent, element);
                            contents.add(imgContent);
                        }
                        break;
                }
            }

            appendToolAwareMessage(messages, message, contents);
        }
        
        // Add system messages from config if not already present
        if (systemPrompt == null && CollectionUtils.isNotEmpty(getSystemMessages())) {
            systemPrompt = String.join("\n", getSystemMessages());
        }
        
        // Build request
        Integer maxTokens = Optional.ofNullable(getMaxCompletionTokens()).orElse(getMaxTokens());

        if (maxTokens == null) {
            maxTokens = Optional.ofNullable(config.getMaxTokens()).orElse(MAX_TOKENS);
        }

        ClaudeMessageRequest.ClaudeMessageRequestBuilder requestBuilder = ClaudeMessageRequest.builder()
                .model(model)
                .messages(messages)
                .maxTokens(maxTokens)
                .topP(getTopP())
                .stopSequences(getStop())
                .system(systemPrompt);

        // Claude 5 rejects temperature altogether:
        //   400 invalid_request_error "`temperature` is deprecated for this model."
        // The request field is @JsonInclude(NON_NULL), so a value that is never set is simply
        // not serialised. It cannot be nulled out in the client configuration instead:
        // LLMAgent.getTemperature() returns a primitive and would NPE.
        if (supportsTemperature(model)) {
            requestBuilder.temperature(
                    Optional.ofNullable(prompt.getTemperature()).orElse(getTemperature()));
        }

        // Apply structured outputs and tools configuration
        applyStructuredOutputsAndTools(requestBuilder, prompt);

        ClaudeMessageRequest request = requestBuilder.build();

        // If system message had cache_control markers, set as content block array
        if (systemContentBlocks != null) {
            request.setSystem(systemContentBlocks);
        }

        // Apply cache policy
        applyCachePolicy(request, prompt.getCachePolicy());
        
        try {
            ClaudeMessageResponse response = client.createMessage(request);
            return mapToModelTextResponse(response);
        } catch (Exception e) {
            log.error("Error calling Claude API", e);
            throw new RuntimeException("Failed to call Claude API", e);
        }
    }
    
    /**
     * Agentic-loop aware message append (Anthropic wire format):
     * <ul>
     *   <li>assistant messages that requested tools are echoed with {@code tool_use}
     *       content blocks (empty text blocks dropped — the API rejects them);</li>
     *   <li>{@link Role#tool} results become {@code tool_result} blocks inside a
     *       <b>user</b> message; consecutive tool results merge into one user message,
     *       as the API requires alternating roles.</li>
     * </ul>
     */
    private void appendToolAwareMessage(List<ClaudeMessage> messages, ModelContentMessage message,
                                        List<ClaudeContent> contents) {
        if (message.getRole() == Role.tool) {
            ClaudeContent toolResult = ClaudeContent.builder()
                    .type(BLOCK_TOOL_RESULT)
                    .toolUseId(message.getToolCallId())
                    .content(joinTextBlocks(contents))
                    .build();

            // Merge consecutive tool results into the previous tool-result user message
            if (!messages.isEmpty()) {
                ClaudeMessage last = messages.get(messages.size() - 1);
                boolean lastIsToolResultUser = Role.user.name().equals(last.getRole())
                        && last.getContent() != null && !last.getContent().isEmpty()
                        && BLOCK_TOOL_RESULT.equals(last.getContent().get(0).getType());
                if (lastIsToolResultUser) {
                    List<ClaudeContent> merged = new ArrayList<>(last.getContent());
                    merged.add(toolResult);
                    last.setContent(merged);
                    return;
                }
            }
            messages.add(ClaudeMessage.contentMessage(Role.user.name(), new ArrayList<>(List.of(toolResult))));
            return;
        }

        String role = message.getRole().name().toLowerCase();

        if (CollectionUtils.isNotEmpty(message.getToolCalls())) {
            List<ClaudeContent> withToolUse = new ArrayList<>();
            for (ClaudeContent content : contents) {
                // Anthropic rejects empty text blocks in assistant tool-use echoes
                if (BLOCK_TEXT.equals(content.getType())
                        && (content.getText() == null || content.getText().isBlank())) {
                    continue;
                }
                withToolUse.add(content);
            }
            for (ToolCall toolCall : message.getToolCalls()) {
                Map<String, Object> input = new LinkedHashMap<>();
                if (toolCall.getFunction() != null && toolCall.getFunction().getArguments() != null) {
                    toolCall.getFunction().getArguments().forEach((key, value) ->
                            input.put(key, ModelUtils.OBJECT_MAPPER.convertValue(value, Object.class)));
                }
                withToolUse.add(ClaudeContent.builder()
                        .type(BLOCK_TOOL_USE)
                        .id(toolCall.getId())
                        .name(toolCall.getFunction() != null ? toolCall.getFunction().getName() : null)
                        .input(input)
                        .build());
            }
            messages.add(ClaudeMessage.contentMessage(role, withToolUse));
            return;
        }

        messages.add(ClaudeMessage.contentMessage(role, contents));
    }

    private static String joinTextBlocks(List<ClaudeContent> contents) {
        StringBuilder sb = new StringBuilder();
        for (ClaudeContent content : contents) {
            if (BLOCK_TEXT.equals(content.getType()) && content.getText() != null) {
                sb.append(content.getText());
            }
        }
        return sb.toString();
    }

    private ModelTextResponse mapToModelTextResponse(ClaudeMessageResponse response) {
        if (response == null) {
            return null;
        }
        
        // Extract content and tool calls
        StringBuilder contentBuilder = new StringBuilder();
        List<ToolCall> toolCalls = new ArrayList<>();
        
        if (response.getContent() != null) {
            for (ClaudeContent content : response.getContent()) {
                if (BLOCK_TEXT.equals(content.getType())) {
                    contentBuilder.append(content.getText());
                } else if (BLOCK_TOOL_USE.equals(content.getType())) {
                    // Convert tool use to tool call
                    Map<String, JsonNode> arguments = new HashMap<>();
                    if (content.getInput() != null) {
                        content.getInput().forEach((key, value) -> {
                            try {
                                JsonNode node = ModelUtils.OBJECT_MAPPER.valueToTree(value);
                                arguments.put(key, node);
                            } catch (Exception e) {
                                log.error("Error converting argument to JsonNode", e);
                            }
                        });
                    }
                    
                    toolCalls.add(ToolCall.builder()
                            .id(content.getId())
                            .type(ToolCall.FUNCTION_TYPE)
                            .function(ToolCall.FunctionCall.builder()
                                    .name(content.getName())
                                    .arguments(arguments)
                                    .build())
                            .build());
                }
            }
        }
        
        String textContent = contentBuilder.toString();
        if (JsonUtils.isJSON(textContent) && !JsonUtils.isValidJSON(textContent)) {
            textContent = JsonUtils.fixIncompleteJSON(textContent);
        }
        
        ModelMessage message = ModelMessage.builder()
                .role(Role.assistant)
                .content(textContent)
                .toolCalls(toolCalls.isEmpty() ? null : toolCalls)
                .build();
        
        ResponseMessage choice = ResponseMessage.builder()
                .index(0)
                .message(message)
                .finishReason(response.getStopReason())
                .build();
        
        // Map usage with cache metrics
        Usage usage = null;
        if (response.getUsage() != null) {
            ClaudeUsage cu = response.getUsage();
            int totalTokens = (cu.getInputTokens() != null ? cu.getInputTokens() : 0) +
                             (cu.getOutputTokens() != null ? cu.getOutputTokens() : 0);

            CacheUsage cacheUsage = null;
            if (cu.getCacheReadInputTokens() != null || cu.getCacheCreationInputTokens() != null) {
                cacheUsage = CacheUsage.builder()
                        .cacheHitTokens(cu.getCacheReadInputTokens())
                        .cacheWriteTokens(cu.getCacheCreationInputTokens())
                        // Claude's "input_tokens" is what remained AFTER the last cache
                        // breakpoint, i.e. exactly the tokens that missed the cache.
                        // Without this, CacheUsage.getHitRatio() computes hit/(hit+0) and
                        // degenerates to 1.0 or 0.0 — it reports "was there any hit at all",
                        // not the token share, which is what callers assume it means.
                        .cacheMissTokens(cu.getInputTokens())
                        .build();
            }

            usage = Usage.builder()
                    .promptTokens(cu.getInputTokens())
                    .completionTokens(cu.getOutputTokens())
                    .totalTokens(totalTokens)
                    .cacheUsage(cacheUsage)
                    .build();
        }
        
        return ModelTextResponse.builder()
                .id(response.getId())
                .method("claude.messages")
                .createdTime(System.currentTimeMillis())
                .model(response.getModel())
                .choices(List.of(choice))
                .usage(usage)
                .build();
    }
    
    @Override
    public StreamingResponse<String> streamTextToText(ModelTextRequest prompt) {
        // Check if streaming is supported
        if (!getCapabilities().contains(Capability.TEXT_TO_TEXT)) {
            throw new UnsupportedCapabilityException("Text to text is not supported");
        }
        
        return new StreamingResponse<String>() {
            private final AtomicBoolean active = new AtomicBoolean(false);
            private final AtomicBoolean cancelled = new AtomicBoolean(false);
            private CompletableFuture<Void> streamFuture;
            
            @Override
            public void subscribe(StreamingCallback<String> callback) {
                if (!active.compareAndSet(false, true)) {
                    callback.onError(new IllegalStateException("Stream already subscribed"));
                    return;
                }
                
                streamFuture = CompletableFuture.runAsync(() -> {
                    try {
                        processStreamingPrompt(prompt, callback, cancelled);
                    } catch (Exception e) {
                        if (!cancelled.get()) {
                            callback.onError(e);
                        }
                    } finally {
                        active.set(false);
                    }
                });
            }
            
            @Override
            public void cancel() {
                cancelled.set(true);
                if (streamFuture != null) {
                    streamFuture.cancel(true);
                }
                active.set(false);
            }
            
            @Override
            public boolean isActive() {
                return active.get();
            }
        };
    }
    
    private void processStreamingPrompt(ModelTextRequest prompt, StreamingCallback<String> callback, AtomicBoolean cancelled) throws Exception {
        // Build Claude request with streaming enabled
        ClaudeMessageRequest request = buildClaudeRequest(prompt);
        request.setStream(true);
        
        String apiKey = config.getApiKey();
        String baseUrl = Optional.ofNullable(config.getBaseUrl()).orElse("https://api.anthropic.com");
        String requestBody = JsonUtils.toJson(request);
        
        // Build HTTP request for streaming
        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/v1/messages"))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .timeout(Duration.ofMinutes(5))
                .build();
        
        // Create SSE subscriber
        SSESubscriber sseSubscriber = new SSESubscriber(callback, cancelled);
        
        // Send request with streaming response
        HttpResponse<Void> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.fromLineSubscriber(sseSubscriber));
        
        // Check for errors
        if (response.statusCode() >= 400) {
            // Try to get error body
            HttpRequest errorRequest = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/v1/messages"))
                    .header("Content-Type", "application/json")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", "2023-06-01")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                    .build();
            HttpResponse<String> errorResponse = httpClient.send(errorRequest, HttpResponse.BodyHandlers.ofString());
            log.error("Error response: {}", errorResponse.body());
            throw new RuntimeException("Claude API error: HTTP " + response.statusCode() + " - " + errorResponse.body());
        }
    }
    
    /**
     * SSE Subscriber for handling streaming responses from Claude
     */
    private static class SSESubscriber implements Flow.Subscriber<String> {
        private final StreamingCallback<String> callback;
        private final AtomicBoolean cancelled;
        private Flow.Subscription subscription;
        private boolean completed = false;
        
        public SSESubscriber(StreamingCallback<String> callback, AtomicBoolean cancelled) {
            this.callback = callback;
            this.cancelled = cancelled;
        }
        
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }
        
        @Override
        public void onNext(String line) {
            if (cancelled.get() || completed) {
                // Don't cancel if already completed - just ignore further messages
                if (cancelled.get() && !completed) {
                    subscription.cancel();
                }
                return;
            }
            
            try {
                // Claude uses SSE format
                if (line.startsWith("data: ")) {
                    String data = line.substring(6).trim();
                    
                    // Parse the JSON event
                    JsonNode eventNode = JsonUtils.fromJson(data, JsonNode.class);
                    if (eventNode != null) {
                        String eventType = eventNode.path("type").asText();
                        
                        switch (eventType) {
                            case "content_block_delta":
                                // Extract text delta
                                JsonNode delta = eventNode.path("delta");
                                String text = delta.path("text").asText(null);
                                if (text != null) {
                                    callback.onNext(text);
                                }
                                break;
                                
                            case "message_stop":
                                // Stream completed
                                completed = true;
                                callback.onComplete();
                                break;
                                
                            case "error":
                                // Error occurred
                                String errorMessage = eventNode.path("error").path("message").asText("Unknown error");
                                completed = true;
                                callback.onError(new RuntimeException("Claude API error: " + errorMessage));
                                break;
                                
                            // Ignore other event types like message_start, content_block_start, etc.
                            default:
                                break;
                        }
                    }
                } else if (line.startsWith("event: ")) {
                    // Claude also sends event type in separate line, we can ignore it
                    // as we parse the type from the JSON data
                }
            } catch (Exception e) {
                log.error("Error processing SSE line: {}", line, e);
                // Continue processing other lines
            }
        }
        
        @Override
        public void onError(Throwable throwable) {
            if (!cancelled.get() && !completed) {
                completed = true;
                callback.onError(throwable);
            }
        }
        
        @Override
        public void onComplete() {
            if (!cancelled.get() && !completed) {
                completed = true;
                callback.onComplete();
            }
        }
    }
    
    private ClaudeMessageRequest buildClaudeRequest(ModelTextRequest prompt) {
        // Extract messages and separate system message
        String systemMessage = null;
        List<ClaudeMessage> messages = new ArrayList<>();
        
        for (ModelContentMessage msg : prompt.getMessages()) {
            if (msg.getRole() == Role.system) {
                // Claude expects system message separately
                if (msg.getContent() != null && !msg.getContent().isEmpty()) {
                    ModelContentElement element = msg.getContent().get(0);
                    if (element.getText() != null) {
                        systemMessage = element.getText();
                    }
                }
            } else {
                // Convert to Claude message format
                List<ClaudeContent> contents = new ArrayList<>();
                if (msg.getContent() != null) {
                    for (ModelContentElement element : msg.getContent()) {
                        if (element.getText() != null) {
                            contents.add(ClaudeContent.builder()
                                    .type(BLOCK_TEXT)
                                    .text(element.getText())
                                    .build());
                        } else if (element.getImage() != null) {
                            contents.add(ClaudeContent.builder()
                                    .type("image")
                                    .source(ClaudeContent.ImageSource.builder()
                                            .type("base64")
                                            .mediaType(element.getImage().getMimeType())
                                            .data(Base64.getEncoder().encodeToString(element.getImage().getImage()))
                                            .build())
                                    .build());
                        }
                    }
                }
                
                appendToolAwareMessage(messages, msg, contents);
            }
        }
        
        // Build request
        String requestModel = Optional.ofNullable(prompt.getModel()).orElse(getModel());
        ClaudeMessageRequest.ClaudeMessageRequestBuilder builder = ClaudeMessageRequest.builder()
                .model(requestModel)
                .messages(messages)
                .maxTokens(MAX_TOKENS);

        // See the comment in processPrompt: Claude 5 rejects temperature.
        if (supportsTemperature(requestModel)) {
            builder.temperature(Optional.ofNullable(prompt.getTemperature()).orElse(getTemperature()));
        }

        if (systemMessage != null) {
            builder.system(systemMessage);
        }

        // Apply structured outputs and tools configuration
        applyStructuredOutputsAndTools(builder, prompt);

        ClaudeMessageRequest request = builder.build();

        // Apply cache policy for streaming requests too
        applyCachePolicy(request, prompt.getCachePolicy());

        return request;
    }

    /**
     * Applies structured outputs and tools configuration to the request builder.
     * Extracted to avoid code duplication between processPrompt and buildClaudeRequest.
     *
     * @param builder Request builder to configure
     * @param prompt  Source prompt with format and tools settings
     */
    private void applyStructuredOutputsAndTools(
            ClaudeMessageRequest.ClaudeMessageRequestBuilder builder,
            ModelTextRequest prompt) {

        // Structured outputs (JSON schema) and effort both go in output_config;
        // thinking is a separate top-level field. Effort/thinking only when set explicitly.
        ClaudeReasoning.Settings reasoning =
                ClaudeReasoning.settingsFor(Optional.ofNullable(prompt.getModel()).orElse(getModel()),
                        prompt.getReasoningEffort());
        ClaudeOutputFormat outputFormat = prompt.getResponseFormat() != null
                ? ClaudeSchemaConverter.convert(prompt.getResponseFormat())
                : null;
        if (outputFormat != null || reasoning.effort() != null) {
            builder.outputConfig(ClaudeOutputConfig.builder()
                    .format(outputFormat)
                    .effort(reasoning.effort())
                    .build());
        }
        if (reasoning.thinking() != null) {
            builder.thinking(reasoning.thinking());
        }

        boolean strictMode = false;
        if (prompt.getResponseFormat() != null) {
            if (outputFormat != null) {
                log.debug("Structured output enabled with schema type: {}", outputFormat.getType());
            }
            // Check if strict mode should be enabled for tools
            if (prompt.getResponseFormat().getJsonSchema() != null &&
                Boolean.TRUE.equals(prompt.getResponseFormat().getJsonSchema().getStrict())) {
                strictMode = true;
            }
        }

        // Handle tools/functions
        List<Tool> modelTools = prompt.getTools();
        if (modelTools == null || modelTools.isEmpty()) {
            modelTools = getTools();
        }

        if (CollectionUtils.isNotEmpty(modelTools) && prompt.getToolMode() != ToolMode.none) {
            builder.tools(ClaudeUtils.convertToClaudeTools(modelTools, strictMode));

            if (prompt.getToolMode() == ToolMode.auto) {
                builder.toolChoice(ToolChoice.builder()
                        .type("auto")
                        .build());
            }
        }
    }

    /**
     * Applies cache policy to a built ClaudeMessageRequest.
     * <ul>
     *   <li>MANUAL: relies on CacheControl markers already set on content elements</li>
     *   <li>AUTO: auto-places cache_control breakpoints on system message and large text blocks</li>
     *   <li>NONE: no caching hints</li>
     * </ul>
     */
    private void applyCachePolicy(ClaudeMessageRequest request, CachePolicy cachePolicy) {
        if (cachePolicy == null || cachePolicy == CachePolicy.NONE) {
            return;
        }

        if (cachePolicy == CachePolicy.AUTO) {
            // Auto-cache system prompt if large enough (>= 1024 tokens ~ 4 chars/token heuristic)
            if (request.getSystem() instanceof String systemText
                    && StringUtils.isNotBlank(systemText)
                    && estimateTokenCount(systemText) >= 1024) {
                request.setSystemWithCache(systemText);
            }

            // Auto-cache conversation history prefix: place breakpoint on the second-to-last message
            // (the last message from history, before the current user message).
            // Claude caches everything from start up to the breakpoint, so this caches
            // system prompt + entire conversation history on every turn.
            List<ClaudeMessage> messages = request.getMessages();
            if (messages != null && messages.size() >= 2) {
                // Second-to-last message = last history message (before current user input)
                ClaudeMessage historyTail = messages.get(messages.size() - 2);
                List<ClaudeContent> contents = historyTail.getContent();
                if (contents != null && !contents.isEmpty()) {
                    ClaudeContent lastContent = contents.get(contents.size() - 1);
                    if (lastContent.getCacheControl() == null) {
                        lastContent.setCacheControl(Map.of("type", "ephemeral"));
                    }
                }
            }
        }
        // MANUAL: cache_control markers are already applied via applyCacheControlFromElement
    }

    /**
     * Copies CacheControl from a unified ModelContentElement to a Claude-specific content block.
     * Only EPHEMERAL type maps to Claude's cache_control; AUTO is ignored since Claude
     * requires explicit breakpoints (unlike OpenAI/DeepSeek which cache automatically).
     */
    private void applyCacheControlFromElement(ClaudeContent claudeContent, ModelContentElement element) {
        if (element.getCacheControl() != null
                && element.getCacheControl().getType() == CacheControl.CacheType.EPHEMERAL) {
            claudeContent.setCacheControl(Map.of("type", "ephemeral"));
        }
    }

    /**
     * Rough token count estimate: ~4 characters per token.
     */
    private static int estimateTokenCount(String text) {
        return text != null ? text.length() / 4 : 0;
    }
}