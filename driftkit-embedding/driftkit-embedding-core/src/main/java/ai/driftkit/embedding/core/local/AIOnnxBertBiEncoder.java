package ai.driftkit.embedding.core.local;

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.OrtSession.Result;
import ai.driftkit.embedding.core.domain.PoolingMode;
import ai.driftkit.embedding.core.util.DriftKitExceptions;
import ai.driftkit.embedding.core.util.ValidationUtils;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.LongBuffer;
import java.nio.file.Path;
import java.util.*;

@Slf4j
public class AIOnnxBertBiEncoder {

    private static final int MAX_SEQUENCE_LENGTH = 510; // 512 - 2 special tokens ([CLS]/[SEP] or <s>/</s>)
    /** Default cap of windows per text: ~8K tokens, so one huge input cannot run inference without bound. */
    public static final int DEFAULT_MAX_WINDOWS = 16;
    /**
     * Characters kept per allowed token before tokenization. A token is far shorter than this in practice; the cut
     * only bounds the tokenizer's own work on huge inputs, the token cap below is the real limit.
     */
    private static final int MAX_CHARS_PER_TOKEN = 32;
    public static final String CLS = "[CLS]";
    public static final String SEP = "[SEP]";

    private final OrtEnvironment environment;
    private final OrtSession session;
    private final Set<String> expectedInputs;
    private final HuggingFaceTokenizer tokenizer;
    private final PoolingMode poolingMode;
    private final boolean addCls;
    private final int maxWindows;

    public AIOnnxBertBiEncoder(String modelPath, String tokenizerPath, PoolingMode poolingMode, boolean addCls) {
        this(modelPath, tokenizerPath, poolingMode, addCls, DEFAULT_MAX_WINDOWS);
    }

    /** @param maxWindows max 512-token windows embedded per text (≥ 1); tokens beyond them are dropped. */
    public AIOnnxBertBiEncoder(String modelPath, String tokenizerPath, PoolingMode poolingMode, boolean addCls,
                               int maxWindows) {
        if (maxWindows < 1) {
            throw DriftKitExceptions.illegalArgument("maxWindows must be >= 1: " + maxWindows);
        }
        this.addCls = addCls;
        this.maxWindows = maxWindows;
        try {
            this.environment = OrtEnvironment.getEnvironment();
            this.session = environment.createSession(modelPath);
            this.expectedInputs = session.getInputNames();

            this.tokenizer = createTokenizer(Path.of(tokenizerPath), addCls);
            this.poolingMode = ValidationUtils.ensureNotNull(poolingMode, "poolingMode");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * No truncation: long texts are split into windows by {@link #inputIdWindows}. {@code addSpecialTokens} only
     * affects {@link #countTokens}; windows get the model's special tokens explicitly.
     */
    static HuggingFaceTokenizer createTokenizer(Path tokenizerPath, boolean addSpecialTokens) throws IOException {
        return HuggingFaceTokenizer.builder().optTokenizerPath(tokenizerPath)
                .optPadding(false)
                .optAddSpecialTokens(addSpecialTokens)
                .optTruncation(false)
                .build();
    }

    public EmbeddingAndTokenCount embed(String text) {
        List<long[]> windows = inputIdWindows(tokenizer, text, addCls, MAX_SEQUENCE_LENGTH, maxWindows);

        List<float[]> embeddings = new ArrayList<>();
        List<Integer> weights = new ArrayList<>();
        int tokenCount = 0;
        for (long[] window : windows) {
            try (Result result = encode(window)) {
                embeddings.add(toEmbedding(result));
            } catch (OrtException e) {
                throw new RuntimeException(e);
            }
            weights.add(window.length);
            tokenCount += window.length;
        }

        float[] embedding = normalize(weightedAverage(embeddings, weights));

        return new EmbeddingAndTokenCount(embedding, tokenCount);
    }

    /**
     * Token ids of {@code text} split into windows of at most {@code maxContentTokens}, each wrapped in the
     * tokenizer's own special tokens when {@code addSpecialTokens} is set: {@code [CLS] … [SEP]} for BERT,
     * {@code <s> … </s>} for XLM-R (multilingual-e5). The special tokens are taken from the tokenizer's post-processor
     * (encoding of an empty string), not hard-coded, so both families work.
     *
     * <p>At most {@code maxWindows} windows are returned: the text is cut to
     * {@code maxWindows * maxContentTokens * }{@value #MAX_CHARS_PER_TOKEN} characters before tokenization and the
     * token ids to {@code maxWindows * maxContentTokens}; what is cut is logged and not embedded.</p>
     */
    static List<long[]> inputIdWindows(HuggingFaceTokenizer tokenizer, String text, boolean addSpecialTokens,
                                       int maxContentTokens, int maxWindows) {
        long maxTokens = (long) maxWindows * maxContentTokens;
        long maxChars = maxTokens * MAX_CHARS_PER_TOKEN;
        String bounded = text;
        if (text.length() > maxChars) {
            int cut = (int) maxChars;
            if (Character.isHighSurrogate(text.charAt(cut - 1))) {
                cut--;
            }
            bounded = text.substring(0, cut);
        }
        long[] content = tokenizer.encode(bounded, false, false).getIds();
        if (content.length > maxTokens) {
            log.warn("Embedding input cut to {} tokens ({} windows); {} tokens dropped",
                    maxTokens, maxWindows, content.length - maxTokens);
            content = Arrays.copyOf(content, (int) maxTokens);
        } else if (bounded.length() < text.length()) {
            log.warn("Embedding input cut to {} characters before tokenization ({} windows); {} characters dropped",
                    bounded.length(), maxWindows, text.length() - bounded.length());
        }
        long[] specials = addSpecialTokens ? tokenizer.encode("", true, false).getIds() : new long[0];
        long[] prefix = specials.length > 0 ? new long[]{specials[0]} : new long[0];
        long[] suffix = specials.length > 1 ? new long[]{specials[specials.length - 1]} : new long[0];

        List<long[]> windows = new ArrayList<>();
        int from = 0;
        do {
            int to = Math.min(content.length, from + maxContentTokens);
            long[] window = new long[prefix.length + (to - from) + suffix.length];
            System.arraycopy(prefix, 0, window, 0, prefix.length);
            System.arraycopy(content, from, window, prefix.length, to - from);
            System.arraycopy(suffix, 0, window, prefix.length + (to - from), suffix.length);
            windows.add(window);
            from = to;
        } while (from < content.length);
        return windows;
    }

    private Result encode(long[] inputIds) throws OrtException {
        long[] attentionMask = new long[inputIds.length];
        Arrays.fill(attentionMask, 1L);
        long[] tokenTypeIds = new long[inputIds.length];

        long[] shape = {1, inputIds.length};

        try (
                OnnxTensor inputIdsTensor = OnnxTensor.createTensor(environment, LongBuffer.wrap(inputIds), shape);
                OnnxTensor attentionMaskTensor = OnnxTensor.createTensor(environment, LongBuffer.wrap(attentionMask), shape);
                OnnxTensor tokenTypeIdsTensor = OnnxTensor.createTensor(environment, LongBuffer.wrap(tokenTypeIds), shape)
        ) {
            Map<String, OnnxTensor> inputs = new HashMap<>();
            inputs.put("input_ids", inputIdsTensor);
            inputs.put("attention_mask", attentionMaskTensor);

            if (expectedInputs.contains("token_type_ids")) {
                inputs.put("token_type_ids", tokenTypeIdsTensor);
            }

            return session.run(inputs);
        }
    }

    private float[] toEmbedding(Result result) throws OrtException {
        float[][] vectors = ((float[][][]) result.get(0).getValue())[0];
        return pool(vectors);
    }

    private float[] pool(float[][] vectors) {
        switch (poolingMode) {
            case CLS:
                return clsPool(vectors);
            case MEAN:
                return meanPool(vectors);
            default:
                throw DriftKitExceptions.illegalArgument("Unknown pooling mode: " + poolingMode);
        }
    }

    private static float[] clsPool(float[][] vectors) {
        return vectors[0];
    }

    private static float[] meanPool(float[][] vectors) {

        int numVectors = vectors.length;
        int vectorLength = vectors[0].length;

        float[] averagedVector = new float[vectorLength];

        for (float[] vector : vectors) {
            for (int j = 0; j < vectorLength; j++) {
                averagedVector[j] += vector[j];
            }
        }

        for (int j = 0; j < vectorLength; j++) {
            averagedVector[j] /= numVectors;
        }

        return averagedVector;
    }

    private float[] weightedAverage(List<float[]> embeddings, List<Integer> weights) {
        if (embeddings.size() == 1) {
            return embeddings.get(0);
        }

        int dimensions = embeddings.get(0).length;

        float[] averagedEmbedding = new float[dimensions];
        int totalWeight = 0;

        for (int i = 0; i < embeddings.size(); i++) {
            int weight = weights.get(i);
            totalWeight += weight;

            for (int j = 0; j < dimensions; j++) {
                averagedEmbedding[j] += embeddings.get(i)[j] * weight;
            }
        }

        for (int j = 0; j < dimensions; j++) {
            averagedEmbedding[j] /= totalWeight;
        }

        return averagedEmbedding;
    }

    private static float[] normalize(float[] vector) {

        float sumSquare = 0;
        for (float v : vector) {
            sumSquare += v * v;
        }
        float norm = (float) Math.sqrt(sumSquare);

        float[] normalizedVector = new float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            normalizedVector[i] = vector[i] / norm;
        }

        return normalizedVector;
    }

    public int countTokens(String text) {
        return tokenizer.tokenize(text).size();
    }

    @Getter
    @Accessors(fluent = true)
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EmbeddingAndTokenCount {
        float[] embedding;
        int tokenCount;
    }
}
