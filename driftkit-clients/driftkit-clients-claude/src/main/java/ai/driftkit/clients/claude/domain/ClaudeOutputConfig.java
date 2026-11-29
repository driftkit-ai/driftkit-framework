package ai.driftkit.clients.claude.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Claude's {@code output_config}: structured output format and effort.
 *
 * <p>Replaces the deprecated top-level {@code output_format} (beta
 * {@code structured-outputs-2025-11-13}). {@code effort} is GA and lives here too —
 * there is no top-level effort parameter.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ClaudeOutputConfig {

    /** JSON schema the response must follow; null for free text. */
    @JsonProperty("format")
    private ClaudeOutputFormat format;

    /** {@code low}, {@code medium}, {@code high}, {@code xhigh} or {@code max}; null = model default. */
    @JsonProperty("effort")
    private String effort;
}
