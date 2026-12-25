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

import java.io.IOException;
import java.nio.LongBuffer;
import java.nio.file.Path;
import java.util.*;

public class AIOnnxBertBiEncoder {

    private static final int MAX_SEQUENCE_LENGTH = 510; // 512 - 2 special tokens ([CLS]/[SEP] or <s>/</s>)
    public static final String CLS = "[CLS]";
    public static final String SEP = "[SEP]";

    private final OrtEnvironment environment;
    private final OrtSession session;
    private final Set<String> expectedInputs;
    private final HuggingFaceTokenizer tokenizer;
    private final PoolingMode poolingMode;
    private final boolean addCls;

    public AIOnnxBertBiEncoder(String modelPath, String tokenizerPath, PoolingMode poolingMode, boolean addCls) {
        this.addCls = addCls;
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
        List<long[]> windows = inputIdWindows(tokenizer, text, addCls, MAX_SEQUENCE_LENGTH);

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
     */
    static List<long[]> inputIdWindows(HuggingFaceTokenizer tokenizer, String text, boolean addSpecialTokens,
                                       int maxContentTokens) {
        long[] content = tokenizer.encode(text, false, false).getIds();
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
