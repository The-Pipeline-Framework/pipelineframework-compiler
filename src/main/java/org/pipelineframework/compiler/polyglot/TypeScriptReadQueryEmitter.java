package org.pipelineframework.compiler.polyglot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.pipelineframework.config.template.PipelineFieldPresence;
import org.pipelineframework.config.template.PipelineTemplateTypeDefinition;
import org.pipelineframework.config.template.PipelineTemplateTypeModel;
import org.pipelineframework.config.template.PipelineTemplateTypeReference;
import org.pipelineframework.orchestrator.release.PipelineReadQueriesDescriptor;
import org.pipelineframework.orchestrator.release.PipelineReadQueryDescriptor;

/**
 * Validates TypeScript polyglot read-query declarations against the pipeline's canonical v3
 * {@link PipelineTemplateTypeModel} and emits schema-v1 {@code META-INF/pipeline/read-queries.json}
 * matching {@link PipelineReadQueriesDescriptor} identically to the Java {@code @ReadQuery} emitter.
 */
public final class TypeScriptReadQueryEmitter {

    public static final String DEFAULT_SOURCE_FILE = "read-queries.source.json";
    private static final int MAX_QUERIES = 256;
    private static final int MAX_SUMMARY_CHARS = 256;
    private static final int MAX_DESCRIPTION_CHARS = 2048;
    private static final Gson CANONICAL_GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Gson PRETTY_GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    private TypeScriptReadQueryEmitter() {
    }

    /** Canonical type names for one declared TypeScript read query. */
    public record ReadQueryTypeBinding(String inputType, String outputType) {
        public ReadQueryTypeBinding {
            Objects.requireNonNull(inputType, "inputType");
            Objects.requireNonNull(outputType, "outputType");
        }
    }

    /** Immutable result of parsing and validating TypeScript read-query declarations. */
    public record EmittedReadQueries(
        PipelineReadQueriesDescriptor descriptor,
        String json,
        Map<String, ReadQueryTypeBinding> typeBindings
    ) {
        public EmittedReadQueries {
            Objects.requireNonNull(descriptor, "descriptor");
            Objects.requireNonNull(json, "json");
            typeBindings = Map.copyOf(Objects.requireNonNull(typeBindings, "typeBindings"));
        }

        public EmittedReadQueries(PipelineReadQueriesDescriptor descriptor, String json) {
            this(descriptor, json, Map.of());
        }
    }

    /**
     * Parses a {@code read-queries.source.json} specification and emits a validated schema-v1
     * {@code META-INF/pipeline/read-queries.json} payload.
     *
     * <p>Each query entry supports:
     * <ul>
     *   <li>{@code queryId}: required, matching {@code ^[a-z][a-z0-9-]{1,63}$}</li>
     *   <li>{@code methods}: required non-empty array of {@code "GET"} and/or {@code "POST"}</li>
     *   <li>{@code summary}, {@code description}: optional strings</li>
     *   <li>{@code inputType} / {@code outputType}: canonical v3 type names in {@code typeModel}
     *       (reusing compiler truth without shadow schemas)</li>
     * </ul>
     */
    public static EmittedReadQueries emit(Path sourceFile, PipelineTemplateTypeModel typeModel) throws IOException {
        Objects.requireNonNull(sourceFile, "sourceFile");
        Objects.requireNonNull(typeModel, "typeModel");
        String raw = Files.readString(sourceFile, StandardCharsets.UTF_8);
        return emitFromJson(raw, typeModel);
    }

    public static EmittedReadQueries emitFromJson(String rawJson, PipelineTemplateTypeModel typeModel) {
        Objects.requireNonNull(rawJson, "rawJson");
        Objects.requireNonNull(typeModel, "typeModel");
        JsonObject root = JsonParser.parseString(rawJson).getAsJsonObject();
        if (!root.has("queries") || !root.get("queries").isJsonArray()) {
            throw new IllegalArgumentException("read-queries source must contain a 'queries' JSON array");
        }
        JsonArray rawQueries = root.getAsJsonArray("queries");
        if (rawQueries.isEmpty()) {
            throw new IllegalArgumentException("read-queries source must declare at least one query");
        }
        if (rawQueries.size() > MAX_QUERIES) {
            throw new IllegalArgumentException("read-queries source exceeds maximum of " + MAX_QUERIES + " queries");
        }

        List<PipelineReadQueryDescriptor> descriptors = new ArrayList<>(rawQueries.size());
        Map<String, ReadQueryTypeBinding> typeBindings = new TreeMap<>();
        Set<String> seenIds = new LinkedHashSet<>();
        for (JsonElement element : rawQueries) {
            if (!element.isJsonObject()) {
                throw new IllegalArgumentException("Each read-query entry must be a JSON object");
            }
            JsonObject q = element.getAsJsonObject();
            String queryId = requireString(q, "queryId");
            if (!PipelineReadQueriesDescriptor.isValidQueryId(queryId)) {
                throw new IllegalArgumentException(
                    "Invalid read queryId '" + queryId + "'; must match " + PipelineReadQueriesDescriptor.QUERY_ID_PATTERN);
            }
            if (!seenIds.add(queryId)) {
                throw new IllegalArgumentException("Duplicate read queryId '" + queryId + "'");
            }
            List<String> methods = parseSortedMethods(q, queryId);
            String summary = optionalString(q, "summary");
            String description = optionalString(q, "description");
            if (summary.length() > MAX_SUMMARY_CHARS) {
                throw new IllegalArgumentException(
                    "Read query '" + queryId + "' summary exceeds " + MAX_SUMMARY_CHARS + " characters");
            }
            if (description.length() > MAX_DESCRIPTION_CHARS) {
                throw new IllegalArgumentException(
                    "Read query '" + queryId + "' description exceeds " + MAX_DESCRIPTION_CHARS + " characters");
            }
            String inputType = requireString(q, "inputType");
            String outputType = requireString(q, "outputType");
            Map<String, Object> inputSchema = deriveSchema(inputType, typeModel, new LinkedHashSet<>(), queryId + " input");
            Map<String, Object> outputSchema = deriveSchema(outputType, typeModel, new LinkedHashSet<>(), queryId + " output");
            if (methods.contains("GET")) {
                validateGetInputSchema(inputSchema, queryId);
            }
            typeBindings.put(queryId, new ReadQueryTypeBinding(inputType, outputType));
            descriptors.add(new PipelineReadQueryDescriptor(
                queryId,
                PipelineReadQueriesDescriptor.expectedPath(queryId),
                methods,
                summary,
                description,
                inputSchema,
                outputSchema));
        }

        descriptors.sort(Comparator.comparing(PipelineReadQueryDescriptor::queryId));
        List<Map<String, Object>> queryMaps = descriptors.stream()
            .map(TypeScriptReadQueryEmitter::toCanonicalQueryMap)
            .toList();

        Map<String, Object> hashPayload = new LinkedHashMap<>();
        hashPayload.put("schemaVersion", PipelineReadQueriesDescriptor.CURRENT_SCHEMA_VERSION);
        hashPayload.put("queries", queryMaps);

        String descriptorHash = sha256Hex(CANONICAL_GSON.toJson(hashPayload));
        String descriptorVersion = "sha256:" + descriptorHash;
        PipelineReadQueriesDescriptor descriptor = new PipelineReadQueriesDescriptor(
            PipelineReadQueriesDescriptor.CURRENT_SCHEMA_VERSION,
            descriptorVersion,
            descriptorHash,
            descriptors);

        Map<String, Object> outputPayload = new LinkedHashMap<>();
        outputPayload.put("schemaVersion", PipelineReadQueriesDescriptor.CURRENT_SCHEMA_VERSION);
        outputPayload.put("descriptorVersion", descriptorVersion);
        outputPayload.put("descriptorHash", descriptorHash);
        outputPayload.put("queries", queryMaps);
        return new EmittedReadQueries(descriptor, PRETTY_GSON.toJson(outputPayload) + "\n", typeBindings);
    }

    private static List<String> parseSortedMethods(JsonObject q, String queryId) {
        if (!q.has("methods") || !q.get("methods").isJsonArray()) {
            throw new IllegalArgumentException("Read query '" + queryId + "' must declare a 'methods' array");
        }
        Set<String> methods = new LinkedHashSet<>();
        for (JsonElement elem : q.getAsJsonArray("methods")) {
            if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Read query '" + queryId + "' methods must be strings");
            }
            String verb = elem.getAsString().trim().toUpperCase(Locale.ROOT);
            if (!PipelineReadQueriesDescriptor.ALLOWED_METHODS.contains(verb)) {
                throw new IllegalArgumentException(
                    "Unsupported HTTP method '" + verb + "' for read query '" + queryId + "' (allowed: GET, POST)");
            }
            if (!methods.add(verb)) {
                throw new IllegalArgumentException(
                    "Duplicate HTTP method '" + verb + "' for read query '" + queryId + "'");
            }
        }
        List<String> sorted = new ArrayList<>(methods);
        sorted.sort(String::compareTo);
        if (sorted.isEmpty()) {
            throw new IllegalArgumentException("Read query '" + queryId + "' must declare at least one HTTP method");
        }
        return sorted;
    }

    private static void validateGetInputSchema(Map<String, Object> inputSchema, String queryId) {
        if (!"object".equals(inputSchema.get("type"))) {
            throw new IllegalArgumentException("GET read query '" + queryId + "' inputType must be a record/object");
        }
        Object rawProps = inputSchema.get("properties");
        if (rawProps instanceof Map<?, ?> props) {
            for (var entry : props.entrySet()) {
                if (entry.getValue() instanceof Map<?, ?> propSchema) {
                    if (propSchema.containsKey("oneOf")) {
                        throw new IllegalArgumentException(
                            "GET read query '" + queryId + "' parameter '" + entry.getKey()
                                + "' must be a scalar type (union/oneOf requires POST)");
                    }
                    Object propType = propSchema.get("type");
                    boolean nonScalar = "object".equals(propType) || "array".equals(propType)
                        || (propType instanceof List<?> list && (list.contains("object") || list.contains("array")));
                    if (nonScalar) {
                        throw new IllegalArgumentException(
                            "GET read query '" + queryId + "' parameter '" + entry.getKey()
                                + "' must be a scalar type (use POST for nested objects/arrays)");
                    }
                }
            }
        }
    }

    private static Map<String, Object> deriveSchema(
        String typeName,
        PipelineTemplateTypeModel model,
        Set<String> visiting,
        String context
    ) {
        PipelineTemplateTypeDefinition def = model.definitions().get(typeName);
        if (def == null) {
            throw new IllegalArgumentException("Unknown canonical type '" + typeName + "' referenced by " + context);
        }
        if (!visiting.add(typeName)) {
            throw new IllegalArgumentException("Cyclic canonical type '" + typeName + "' in read query " + context);
        }
        try {
            if (def instanceof PipelineTemplateTypeDefinition.RecordType record) {
                Map<String, Object> properties = new TreeMap<>();
                List<String> required = new ArrayList<>();
                for (PipelineTemplateTypeDefinition.Field field : record.fields()) {
                    Map<String, Object> fieldSchema = deriveRefSchema(field.type(), model, visiting, context);
                    if (field.repeated()) {
                        Map<String, Object> arraySchema = new TreeMap<>();
                        arraySchema.put("items", fieldSchema);
                        arraySchema.put("type", "array");
                        properties.put(field.name(), arraySchema);
                    } else {
                        if (field.nullability() == org.pipelineframework.config.template.PipelineFieldNullability.NULLABLE) {
                            Object baseType = fieldSchema.get("type");
                            if (baseType instanceof String s) {
                                Map<String, Object> nullable = new TreeMap<>(fieldSchema);
                                nullable.put("type", List.of(s, "null"));
                                if (fieldSchema.get("enum") instanceof List<?> values) {
                                    List<Object> nullableEnum = new ArrayList<>(values);
                                    if (!nullableEnum.contains(null)) {
                                        nullableEnum.add(null);
                                    }
                                    nullable.put("enum", nullableEnum);
                                }
                                fieldSchema = nullable;
                            }
                        }
                        properties.put(field.name(), fieldSchema);
                    }
                    if (field.presence() != PipelineFieldPresence.OPTIONAL) {
                        required.add(field.name());
                    }
                }
                required.sort(String::compareTo);
                Map<String, Object> out = new TreeMap<>();
                out.put("additionalProperties", false);
                out.put("properties", properties);
                if (!required.isEmpty()) {
                    out.put("required", required);
                }
                out.put("type", "object");
                return out;
            }
            if (def instanceof PipelineTemplateTypeDefinition.WrapperType wrapper) {
                Map<String, Object> out = scalarSchema(wrapper.wraps().name());
                if (!wrapper.constraints().allowedValues().isEmpty()) {
                    out.put("enum", new ArrayList<>(wrapper.constraints().allowedValues()));
                }
                return out;
            }
            if (def instanceof PipelineTemplateTypeDefinition.AliasType alias) {
                return deriveRefSchema(alias.target(), model, visiting, context);
            }
            PipelineTemplateTypeDefinition.UnionType union = (PipelineTemplateTypeDefinition.UnionType) def;
            List<Map<String, Object>> oneOf = new ArrayList<>();
            union.variants().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    Map<String, Object> props = new TreeMap<>();
                    props.put("discriminator", Map.of("const", entry.getKey(), "type", "string"));
                    props.put("value", deriveRefSchema(entry.getValue().payload(), model, visiting, context));
                    Map<String, Object> variantObj = new TreeMap<>();
                    variantObj.put("additionalProperties", false);
                    variantObj.put("properties", props);
                    variantObj.put("required", List.of("discriminator", "value"));
                    variantObj.put("type", "object");
                    oneOf.add(variantObj);
                });
            Map<String, Object> out = new TreeMap<>();
            out.put("oneOf", oneOf);
            return out;
        } finally {
            visiting.remove(typeName);
        }
    }

    private static Map<String, Object> deriveRefSchema(
        PipelineTemplateTypeReference ref,
        PipelineTemplateTypeModel model,
        Set<String> visiting,
        String context
    ) {
        if (ref instanceof PipelineTemplateTypeReference.Named named) {
            return deriveSchema(named.name(), model, visiting, context);
        }
        if (ref instanceof PipelineTemplateTypeReference.Scalar scalar) {
            return scalarSchema(scalar.name());
        }
        PipelineTemplateTypeReference.MapType map = (PipelineTemplateTypeReference.MapType) ref;
        Map<String, Object> out = new TreeMap<>();
        out.put("additionalProperties", deriveRefSchema(map.valueType(), model, visiting, context));
        out.put("type", "object");
        return out;
    }

    private static Map<String, Object> scalarSchema(String scalarName) {
        Map<String, Object> out = new TreeMap<>();
        switch (scalarName) {
            case "bool" -> out.put("type", "boolean");
            case "int32" -> {
                out.put("format", "int32");
                out.put("type", "integer");
            }
            case "int64" -> {
                out.put("format", "int64");
                out.put("type", "integer");
            }
            case "float32", "float64" -> out.put("type", "number");
            case "decimal" -> {
                out.put("pattern", "^-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?$");
                out.put("type", "string");
            }
            case "payload_ref" -> out.put("type", "object");
            default -> out.put("type", "string");
        }
        return out;
    }

    private static Map<String, Object> toCanonicalQueryMap(PipelineReadQueryDescriptor query) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("queryId", query.queryId());
        map.put("path", query.path());
        map.put("methods", query.methods());
        if (!query.summary().isEmpty()) {
            map.put("summary", query.summary());
        }
        if (!query.description().isEmpty()) {
            map.put("description", query.description());
        }
        map.put("inputSchema", query.inputSchema());
        map.put("outputSchema", query.outputSchema());
        return map;
    }

    private static String requireString(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonPrimitive() || !obj.get(key).getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("read-queries entry missing required string field '" + key + "'");
        }
        String value = obj.get(key).getAsString().trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("read-queries entry field '" + key + "' must not be blank");
        }
        return value;
    }

    private static String optionalString(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return "";
        }
        return obj.get(key).getAsString();
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
