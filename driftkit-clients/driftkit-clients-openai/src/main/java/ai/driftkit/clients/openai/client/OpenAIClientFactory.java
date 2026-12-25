package ai.driftkit.clients.openai.client;

import feign.Feign;
import feign.Request;
import feign.Retryer;
import feign.jackson.JacksonDecoder;
import feign.jackson.JacksonEncoder;
import feign.slf4j.Slf4jLogger;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class OpenAIClientFactory {

    private static final int DEFAULT_CONNECT_TIMEOUT_SECONDS = 30;
    private static final int DEFAULT_READ_TIMEOUT_SECONDS = 300; // 5 minutes for long-running requests

    public static OpenAIApiClient createClient(String apiKey, String host) {
        return createClient(apiKey, host, null, null);
    }

    /**
     * Creates an OpenAI API client with configurable timeouts.
     *
     * @param apiKey API key for authentication
     * @param host Base URL
     * @param connectTimeoutSeconds Connection timeout in seconds (default: 30)
     * @param readTimeoutSeconds Read timeout in seconds (default: 300 / 5 minutes)
     * @return Configured OpenAIApiClient
     */
    public static OpenAIApiClient createClient(String apiKey, String host,
                                                Integer connectTimeoutSeconds,
                                                Integer readTimeoutSeconds) {
        return createClient(apiKey, host, connectTimeoutSeconds, readTimeoutSeconds, null);
    }

    /**
     * Same as {@link #createClient(String, String, Integer, Integer)} with a retry setting.
     *
     * @param retryMaxAttempts total attempts on IO errors (connect failures, read timeouts), first included.
     *                         {@code null} or {@code <= 1}: no retry (default; the caller owns retries).
     *                         Feign's own default was 5 attempts, which multiplied with callers' retries.
     */
    public static OpenAIApiClient createClient(String apiKey, String host,
                                                Integer connectTimeoutSeconds,
                                                Integer readTimeoutSeconds,
                                                Integer retryMaxAttempts) {
        int connectTimeout = (connectTimeoutSeconds != null && connectTimeoutSeconds > 0)
                ? connectTimeoutSeconds : DEFAULT_CONNECT_TIMEOUT_SECONDS;
        int readTimeout = (readTimeoutSeconds != null && readTimeoutSeconds > 0)
                ? readTimeoutSeconds : DEFAULT_READ_TIMEOUT_SECONDS;

        log.debug("Creating OpenAI client with connectTimeout={}s, readTimeout={}s", connectTimeout, readTimeout);

        return Feign.builder()
                .encoder(new JacksonEncoder())
                .decoder(new JacksonDecoder())
                .requestInterceptor(template -> template.header("Authorization", "Bearer " + apiKey))
                .logger(new Slf4jLogger(OpenAIApiClient.class))
                .logLevel(feign.Logger.Level.FULL)
                .options(new Request.Options(connectTimeout * 1000, readTimeout * 1000))
                .retryer(retryer(retryMaxAttempts))
                .target(OpenAIApiClient.class, host);
    }

    static Retryer retryer(Integer retryMaxAttempts) {
        if (retryMaxAttempts == null || retryMaxAttempts <= 1) {
            return Retryer.NEVER_RETRY;
        }
        return new Retryer.Default(100, 1000, retryMaxAttempts);
    }
}
