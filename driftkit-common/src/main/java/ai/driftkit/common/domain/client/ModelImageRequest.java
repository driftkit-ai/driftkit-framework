package ai.driftkit.common.domain.client;

import ai.driftkit.common.domain.client.ModelContentMessage.ModelContentElement.ImageData;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ModelImageRequest {

    // Model to use, e.g., "dall-e-3"
    private String model;

    private String prompt;

    // Number of images to generate, default is 1
    private Integer n = 1;

    // Size of the image, e.g., "1024x1024"
    private String size = "1024x1024";

    // Quality as string to support different models with different quality enums
    private String quality;

    /**
     * Reference images for image-conditioned generation (multi-reference compose / edit), in the
     * order the prompt refers to them ("Image 1", "Image 2", ...). Null or empty = pure text-to-image.
     * Currently honoured by SeedreamModelClient only; other providers ignore the field.
     */
    private List<ImageData> referenceImages;

    // Optional seed for reproducible sampling where the provider supports it
    private Long seed;

    public enum Quality {
        standard, hd, low, high, medium;
    }
}