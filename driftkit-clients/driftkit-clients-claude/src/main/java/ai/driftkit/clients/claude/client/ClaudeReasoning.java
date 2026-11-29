package ai.driftkit.clients.claude.client;

import ai.driftkit.common.domain.client.ModelTextRequest.ReasoningEffort;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps driftkit's {@link ReasoningEffort} onto Claude's {@code thinking} and
 * {@code output_config.effort}, per model generation.
 *
 * <p>Only an explicit effort is mapped: {@code null} sends nothing and the model keeps its own
 * default, so existing callers see no change.
 *
 * <ul>
 *   <li>{@code none} / {@code minimal} — thinking off. The wire form differs: Sonnet 5.5+ takes
 *       {@code {"type":"between_tools"}} ({@code disabled} is a 400 there); Claude 4.6 – 5 and
 *       Haiku 5.5 take {@code {"type":"disabled"}}; Opus 5.5+, Fable and Mythos cannot turn thinking
 *       off at all, so the closest is effort {@code low}. Older models do not think by default.</li>
 *   <li>{@code low} / {@code medium} / {@code high} — {@code output_config.effort} on models that
 *       support it (Opus 4.5, every 4.6+ model); ignored elsewhere, where it would be a 400.</li>
 *   <li>{@code dynamic} — adaptive thinking on 4.6+.</li>
 * </ul>
 */
final class ClaudeReasoning {

    /** {@code claude-<family>-<major>[-<minor>][-<yyyymmdd>]}; minor is one digit, a date is eight. */
    private static final Pattern MODEL = Pattern.compile(
            "^claude-(sonnet|opus|haiku|fable|mythos)-(\\d+)(?:-(\\d)(?!\\d))?.*");

    static final Map<String, Object> THINKING_OFF_BETWEEN_TOOLS = Map.of("type", "between_tools");
    static final Map<String, Object> THINKING_DISABLED = Map.of("type", "disabled");
    static final Map<String, Object> THINKING_ADAPTIVE = Map.of("type", "adaptive");

    /** What to put on the request: either part may be null. */
    record Settings(Map<String, Object> thinking, String effort) {
        static final Settings NONE = new Settings(null, null);
    }

    private ClaudeReasoning() {
    }

    static Settings settingsFor(String model, ReasoningEffort effort) {
        if (effort == null || model == null) {
            return Settings.NONE;
        }
        Matcher m = MODEL.matcher(model);
        if (!m.matches()) {
            return Settings.NONE; // claude-3-x and unknown ids: no thinking/effort parameters
        }
        String family = m.group(1);
        int version = Integer.parseInt(m.group(2)) * 10 + (m.group(3) != null ? Integer.parseInt(m.group(3)) : 0);

        boolean alwaysThinks = family.equals("fable") || family.equals("mythos")
                || (family.equals("opus") && version >= 55);
        boolean effortSupported = version >= 46 || (family.equals("opus") && version >= 45);

        return switch (effort) {
            case none, minimal -> {
                if (alwaysThinks) {
                    yield new Settings(null, "low");
                }
                if (family.equals("sonnet") && version >= 55) {
                    yield new Settings(THINKING_OFF_BETWEEN_TOOLS, null);
                }
                if (version >= 46) {
                    yield new Settings(THINKING_DISABLED, null);
                }
                yield Settings.NONE;
            }
            case low, medium, high -> effortSupported ? new Settings(null, effort.name()) : Settings.NONE;
            case dynamic -> version >= 46 ? new Settings(THINKING_ADAPTIVE, null) : Settings.NONE;
        };
    }
}
