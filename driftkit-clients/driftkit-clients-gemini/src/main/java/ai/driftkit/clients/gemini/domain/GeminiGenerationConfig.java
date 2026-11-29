package ai.driftkit.clients.gemini.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class GeminiGenerationConfig {
    
    @JsonProperty("temperature")
    private Double temperature;
    
    @JsonProperty("topP")
    private Double topP;
    
    @JsonProperty("topK")
    private Integer topK;
    
    @JsonProperty("candidateCount")
    private Integer candidateCount;
    
    @JsonProperty("maxOutputTokens")
    private Integer maxOutputTokens;
    
    @JsonProperty("stopSequences")
    private List<String> stopSequences;
    
    @JsonProperty("presencePenalty")
    private Double presencePenalty;
    
    @JsonProperty("frequencyPenalty")
    private Double frequencyPenalty;
    
    @JsonProperty("responseMimeType")
    private String responseMimeType; // text/plain, application/json, text/x.enum
    
    @JsonProperty("responseSchema")
    private GeminiSchema responseSchema; // JSON schema for structured output
    
    @JsonProperty("responseLogprobs")
    private Boolean responseLogprobs;
    
    @JsonProperty("logprobs")
    private Integer logprobs; // Number of top logprobs to return
    
    @JsonProperty("thinkingConfig")
    private ThinkingConfig thinkingConfig;
    
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ThinkingConfig {
        @JsonProperty("thinkingBudget")
        private Integer thinkingBudget; // 0 to disable, -1 for dynamic, or specific token count

        /**
         * Gemini 4 (gemini-4-argon, 31.10.2026) rejects thinkingBudget ("Thinking budget is not
         * supported for this model. Use thinking level instead") and accepts LOW / MEDIUM / HIGH;
         * MINIMAL is unsupported. Mutually exclusive with thinkingBudget.
         */
        @JsonProperty("thinkingLevel")
        private String thinkingLevel;

        @JsonProperty("includeThoughts")
        private Boolean includeThoughts; // Include synthesized thoughts in response
    }
}