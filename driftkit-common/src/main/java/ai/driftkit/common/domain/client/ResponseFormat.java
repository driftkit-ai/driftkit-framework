package ai.driftkit.common.domain.client;

import ai.driftkit.common.utils.JsonSchemaGenerator;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ResponseFormat {
    private ResponseType type;

    private JsonSchema jsonSchema;
    
    public enum ResponseType {
        IMAGE("image"),
        TEXT("text"),
        JSON_OBJECT("json_object"),
        JSON_SCHEMA("json_schema");
        
        private final String value;
        
        ResponseType(String value) {
            this.value = value;
        }
        
        public String getValue() {
            return value;
        }
        
        @JsonValue
        public String toString() {
            return value;
        }
        
        @JsonCreator
        public static ResponseType fromValue(String value) {
            for (ResponseType type : values()) {
                if (type.value.equals(value)) {
                    return type;
                }
            }
            throw new IllegalArgumentException("Unknown ResponseType: " + value);
        }
    }

    public static <T> ResponseFormat jsonObject(T obj) {
        if (obj == null) {
            return new ResponseFormat(ResponseType.JSON_OBJECT, null);
        }

        Class<?> clazz;

        if (obj instanceof Class<?>) {
            clazz = (Class<?>) obj;
        } else {
            clazz = obj.getClass();
        }

        return new ResponseFormat(ResponseType.JSON_SCHEMA, JsonSchemaGenerator.generateSchema(clazz));
    }

    public static <T> ResponseFormat jsonSchema(Class<T> clazz) {
        return new ResponseFormat(ResponseType.JSON_SCHEMA, JsonSchemaGenerator.generateSchema(clazz));
    }

    public static ResponseFormat jsonObject() {
        return new ResponseFormat(ResponseType.JSON_OBJECT, null);
    }

    public static ResponseFormat text() {
        return new ResponseFormat(ResponseType.TEXT, null);
    }

    public static ResponseFormat image() {
        return new ResponseFormat(ResponseType.IMAGE, null);
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class JsonSchema {
        @JsonProperty("title")
        private String title;

        @JsonProperty("type")
        private String type;

        @JsonProperty("properties")
        private Map<String, SchemaProperty> properties;

        @JsonProperty("required")
        private List<String> required;

        @JsonProperty("additionalProperties")
        private Boolean additionalProperties;
        
        @JsonProperty("strict")
        private Boolean strict;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SchemaProperty {
        @JsonProperty("type")
        private String type;

        @JsonProperty("description")
        private String description;

        @JsonProperty("enum")
        private List<String> enumValues;

        @JsonProperty("properties")
        private Map<String, SchemaProperty> properties;

        @JsonProperty("required")
        private List<String> required;

        @JsonProperty("items")
        private SchemaProperty items;

        @JsonProperty("additionalProperties")
        private Object additionalProperties;

        /**
         * JSON-schema {@code pattern} for a string property; set explicitly by the caller (never by
         * {@link JsonSchemaGenerator}). {@code null} by default and then not serialized, so schemas without it are
         * unchanged on every client.
         */
        @JsonProperty("pattern")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String pattern;

        /** The constructor as it was before {@link #pattern}: callers compiled against it keep working. */
        public SchemaProperty(String type, String description, List<String> enumValues,
                              Map<String, SchemaProperty> properties, List<String> required, SchemaProperty items,
                              Object additionalProperties) {
            this(type, description, enumValues, properties, required, items, additionalProperties, null);
        }
    }
}
