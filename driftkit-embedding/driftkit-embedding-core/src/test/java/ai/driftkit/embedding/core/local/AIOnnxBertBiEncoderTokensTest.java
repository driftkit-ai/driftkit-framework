package ai.driftkit.embedding.core.local;

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/**
 * Input ids built for the ONNX model: the tokenizer's own special tokens around every window, for BERT
 * ({@code [CLS]}/{@code [SEP]}) and XLM-R ({@code <s>}/{@code </s>}, multilingual-e5) alike. Before the fix the
 * encoder inserted the literal strings "CLS"/"SEP" as text and never used {@code <s>}/{@code </s>}.
 */
public class AIOnnxBertBiEncoderTokensTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void xlmrStyleTokenizerGetsSAndSlashS() throws IOException {
        HuggingFaceTokenizer tokenizer = tokenizer("<s>", 0, "</s>", 2);

        List<long[]> windows = AIOnnxBertBiEncoder.inputIdWindows(tokenizer, "query: мия пьёт кофе", true, 510, 16);

        assertEquals(1, windows.size());
        assertArrayEquals(new long[]{0, 3, 4, 5, 6, 2}, windows.get(0));
    }

    @Test
    public void bertStyleTokenizerGetsClsAndSep() throws IOException {
        HuggingFaceTokenizer tokenizer = tokenizer("[CLS]", 101, "[SEP]", 102);

        List<long[]> windows = AIOnnxBertBiEncoder.inputIdWindows(tokenizer, "мия пьёт кофе", true, 510, 16);

        assertArrayEquals(new long[]{101, 4, 5, 6, 102}, windows.get(0));
    }

    @Test
    public void longTextIsSplitAndEveryWindowIsWrapped() throws IOException {
        HuggingFaceTokenizer tokenizer = tokenizer("<s>", 0, "</s>", 2);

        List<long[]> windows = AIOnnxBertBiEncoder.inputIdWindows(tokenizer, "query: мия пьёт кофе мия", true, 2, 16);

        assertEquals(3, windows.size());
        assertArrayEquals(new long[]{0, 3, 4, 2}, windows.get(0));
        assertArrayEquals(new long[]{0, 5, 6, 2}, windows.get(1));
        assertArrayEquals(new long[]{0, 4, 2}, windows.get(2));
    }

    @Test
    public void withoutSpecialTokensIdsAreRaw() throws IOException {
        HuggingFaceTokenizer tokenizer = tokenizer("<s>", 0, "</s>", 2);

        List<long[]> windows = AIOnnxBertBiEncoder.inputIdWindows(tokenizer, "мия пьёт кофе", false, 510, 16);

        assertArrayEquals(new long[]{4, 5, 6}, windows.get(0));
    }

    @Test
    public void windowsAreCappedAndTheTailIsDropped() throws IOException {
        HuggingFaceTokenizer tokenizer = tokenizer("<s>", 0, "</s>", 2);

        // 5 content tokens, 2 per window: uncapped that is 3 windows; capped at 2 the last token is dropped.
        List<long[]> windows = AIOnnxBertBiEncoder.inputIdWindows(tokenizer, "query: мия пьёт кофе мия", true, 2, 2);

        assertEquals(2, windows.size());
        assertArrayEquals(new long[]{0, 3, 4, 2}, windows.get(0));
        assertArrayEquals(new long[]{0, 5, 6, 2}, windows.get(1));
    }

    @Test
    public void hugeTextIsCutBeforeTokenization() throws IOException {
        HuggingFaceTokenizer tokenizer = tokenizer("<s>", 0, "</s>", 2);
        String huge = "мия ".repeat(1_000_000); // 4M characters, 1M tokens

        List<long[]> windows = AIOnnxBertBiEncoder.inputIdWindows(tokenizer, huge, true, 510, 2);

        assertEquals(2, windows.size());
        assertEquals(512, windows.get(0).length);
        assertEquals(512, windows.get(1).length);
    }

    /** Tiny word-level tokenizer.json with a {@code TemplateProcessing} post-processor like the real ones. */
    private HuggingFaceTokenizer tokenizer(String bos, int bosId, String eos, int eosId) throws IOException {
        String json = """
                {"version":"1.0","truncation":null,"padding":null,
                 "added_tokens":[
                  {"id":%2$d,"content":"%1$s","single_word":false,"lstrip":false,"rstrip":false,"normalized":false,"special":true},
                  {"id":%4$d,"content":"%3$s","single_word":false,"lstrip":false,"rstrip":false,"normalized":false,"special":true}],
                 "normalizer":null,
                 "pre_tokenizer":{"type":"WhitespaceSplit"},
                 "post_processor":{"type":"TemplateProcessing",
                  "single":[{"SpecialToken":{"id":"%1$s","type_id":0}},{"Sequence":{"id":"A","type_id":0}},{"SpecialToken":{"id":"%3$s","type_id":0}}],
                  "pair":[{"SpecialToken":{"id":"%1$s","type_id":0}},{"Sequence":{"id":"A","type_id":0}},{"SpecialToken":{"id":"%3$s","type_id":0}},{"Sequence":{"id":"B","type_id":1}},{"SpecialToken":{"id":"%3$s","type_id":1}}],
                  "special_tokens":{"%1$s":{"id":"%1$s","ids":[%2$d],"tokens":["%1$s"]},"%3$s":{"id":"%3$s","ids":[%4$d],"tokens":["%3$s"]}}},
                 "decoder":null,
                 "model":{"type":"WordLevel","unk_token":"<unk>",
                  "vocab":{"%1$s":%2$d,"<unk>":1,"%3$s":%4$d,"query:":3,"мия":4,"пьёт":5,"кофе":6}}}
                """.formatted(bos, bosId, eos, eosId);
        Path file = tmp.newFile("tokenizer-" + bosId + ".json").toPath();
        Files.writeString(file, json, StandardCharsets.UTF_8);
        return AIOnnxBertBiEncoder.createTokenizer(file, true);
    }
}
