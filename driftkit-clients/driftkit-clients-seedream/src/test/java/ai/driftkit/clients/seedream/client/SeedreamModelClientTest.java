package ai.driftkit.clients.seedream.client;

import ai.driftkit.common.domain.client.ModelContentMessage.ModelContentElement.ImageData;
import ai.driftkit.common.domain.client.ModelImageRequest;
import ai.driftkit.config.EtlConfig.VaultConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SeedreamModelClientTest {

    private SeedreamModelClient client() {
        VaultConfig c = new VaultConfig();
        c.setName("seedream");
        c.setApiKey("k");
        return (SeedreamModelClient) new SeedreamModelClient().init(c);
    }

    @Test
    void bodyCarriesReferencesInOrderAsDataUris() throws Exception {
        ModelImageRequest r = ModelImageRequest.builder().prompt("p").size("2K")
                .referenceImages(List.of(new ImageData(new byte[]{1}, "image/JPEG"),
                        new ImageData(new byte[]{2}, "image/png"))).build();
        JsonNode b = new ObjectMapper().readTree(client().buildBody("m", r, r.getReferenceImages()));
        assertEquals("m", b.get("model").asText());
        assertEquals("data:image/jpeg;base64,AQ==", b.get("image").get(0).asText());
        assertEquals("data:image/png;base64,Ag==", b.get("image").get(1).asText());
        assertEquals("b64_json", b.get("response_format").asText());
        assertFalse(b.get("watermark").asBoolean());
    }

    @Test
    void textOnlyHasNoImageField() throws Exception {
        ModelImageRequest r = ModelImageRequest.builder().prompt("p").build();
        JsonNode b = new ObjectMapper().readTree(client().buildBody("m", r, List.of()));
        assertNull(b.get("image"));
    }

    @Test
    void tooManyReferencesFailFast() {
        List<ImageData> refs = java.util.stream.IntStream.range(0, 11)
                .mapToObj(i -> new ImageData(new byte[]{1}, "image/png")).toList();
        assertThrows(IllegalArgumentException.class, () -> client().textToImage(
                ModelImageRequest.builder().prompt("p").referenceImages(refs).build()));
    }

    @Test
    void parsesImageAndErrors() {
        String ok = "{\"data\":[{\"b64_json\":\"" + Base64.getEncoder().encodeToString(new byte[]{9}) + "\"}]}";
        assertArrayEquals(new byte[]{9}, SeedreamModelClient.parse(200, ok).getImage());

        var e = assertThrows(SeedreamModelClient.SeedreamApiException.class, () -> SeedreamModelClient.parse(400,
                "{\"error\":{\"code\":\"OutputImageSensitiveContentDetected\",\"message\":\"x\"}}"));
        assertTrue(e.isSafetyRefusal());
        assertThrows(SeedreamModelClient.SeedreamApiException.class,
                () -> SeedreamModelClient.parse(200, "{\"data\":[]}"));
    }
}
