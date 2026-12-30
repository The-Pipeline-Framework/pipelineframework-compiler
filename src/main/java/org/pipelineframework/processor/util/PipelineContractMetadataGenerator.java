package org.pipelineframework.processor.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Function;
import java.util.logging.Logger;
import javax.annotation.processing.ProcessingEnvironment;
import javax.tools.StandardLocation;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.squareup.javapoet.TypeName;
import org.pipelineframework.config.pipeline.*;
import org.pipelineframework.config.boundary.PipelineHttpPayloadBoundaryConfig;
import org.pipelineframework.config.template.PipelineTemplateConfig;
import org.pipelineframework.config.template.PipelineTemplateTypeDefinition;
import org.pipelineframework.config.template.PipelineTemplateTypeModel;
import org.pipelineframework.config.template.PipelineTemplateTypeReference;
import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.composition.PipelineCompositionContractProjector;
import org.pipelineframework.orchestrator.composition.PipelineCompositionDescriptor;
import org.pipelineframework.orchestrator.release.PipelineContractDescriptor;
import org.pipelineframework.processor.ir.GenerationTarget;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.PipelineTransport;
import org.pipelineframework.processor.ir.StreamingShape;
import org.pipelineframework.processor.mapping.PipelineRuntimeMapping;
import org.pipelineframework.processor.routing.V3JavaTypeResolver;

/**
 * Generates deterministic semantic pipeline contract metadata for coordinator/worker validation.
 */
public class PipelineContractMetadataGenerator {

    private static final String CONTRACT_RESOURCE_PATH = PipelineContractDescriptor.RESOURCE_PATH;
    private static final Logger LOGGER = Logger.getLogger(PipelineContractMetadataGenerator.class.getName());
    private static final Gson CANONICAL_GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Gson PRETTY_GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    private final Optional<ProcessingEnvironment> processingEnv;

    /** Creates a metadata renderer without a JSR-269 output host. */
    public PipelineContractMetadataGenerator() {
        this.processingEnv = Optional.empty();
    }

    /**
     * Creates a metadata generator.
     *
     * @param processingEnv processing environment
     */
    public PipelineContractMetadataGenerator(ProcessingEnvironment processingEnv) {
        this.processingEnv = Optional.ofNullable(processingEnv);
    }

    /**
     * Writes META-INF/pipeline/pipeline-contract.json when pipeline steps are available.
     *
     * @param ctx compilation context
     * @throws IOException when writing fails
     */
    public void writePipelineContract(PipelineCompilationContext ctx) throws IOException {
        if (ctx == null || (ctx.getStepModels() == null || ctx.getStepModels().isEmpty())
            && !hasHttpPayloadBoundaries(ctx)) {
            return;
        }
        List<Map<String, Object>> steps = ctx.getStepModels() == null ? List.of() : stepDescriptors(ctx);
        if (steps.isEmpty() && !hasHttpPayloadBoundaries(ctx)) {
            return;
        }

        String pipelineId = resolvePipelineId(ctx);
        Map<String, Object> canonicalTypes = canonicalTypes(ctx);
        PipelineCompositionDescriptor composition = ctx.getResolvedPipelineDefinitionGraph()
            .map(graph -> new PipelineCompositionContractProjector().project(graph))
            .orElseGet(PipelineCompositionDescriptor::empty);
        Map<String, Object> rootBoundary = rootBoundary(ctx, composition);
        org.pipelineframework.orchestrator.release.PipelinePlacementDescriptor placement = ctx.getPlacementDescriptor();
        PipelineYamlConfig effectiveConfig = loadPipelineConfig(ctx);
        List<Map<String, Object>> capabilityImports = new ConnectorOperationProvenanceProjector().project(
            effectiveConfig, ctx.getModuleDir(),
            org.pipelineframework.connector.ConnectorProviderManifestLoader.metadataClassLoader(
                PipelineContractMetadataGenerator.class), ctx.getResolvedOperationRepresentations());
        boolean hasContributedTypes = ctx.getPipelineTemplateConfig() != null
            && !ctx.getPipelineTemplateConfig().typeModel().contributedTypeIdentities().isEmpty();
        List<Map<String, Object>> importedDefinitions = importedDefinitions(ctx);
        List<Map<String, Object>> httpPayloadBoundaries = httpPayloadBoundaries(ctx);
        Map<String, Object> inboundEvent = inboundEvent(ctx, effectiveConfig);
        int schemaVersion = composition.present() || placement.present() || hasContributedTypes || !importedDefinitions.isEmpty()
            || !capabilityImports.isEmpty() || !httpPayloadBoundaries.isEmpty() || !rootBoundary.isEmpty()
            || !inboundEvent.isEmpty()
            ? 3 : canonicalTypes.isEmpty() ? 1 : 2;
        var contractWithoutHash = contractMetadata(schemaVersion, pipelineId,
            ctx.getPlatformMode() == null ? "COMPUTE" : ctx.getPlatformMode().name(),
            ctx.getTransportMode() == null ? "GRPC" : ctx.getTransportMode().name(),
            Optional.ofNullable(blankToNull(ctx.getModuleName())), ctx.isPluginHost(),
            Optional.ofNullable(ctx.getRuntimeMapping()).map(mapping -> mapping.layout().name()),
            steps, canonicalTypes);
        if (!rootBoundary.isEmpty()) contractWithoutHash.put("rootBoundary", rootBoundary);
        if (composition.present()) {
            contractWithoutHash.put("composition", composition);
        }
        if (placement.present()) {
            contractWithoutHash.put("placement", placement);
        }
        if (schemaVersion == 3) {
            contractWithoutHash.put("importedDefinitions", importedDefinitions);
            contractWithoutHash.put("capabilityImports", capabilityImports);
            if (!httpPayloadBoundaries.isEmpty()) {
                contractWithoutHash.put("httpPayloadBoundaries", httpPayloadBoundaries);
            }
            if (!inboundEvent.isEmpty()) {
                contractWithoutHash.put("inboundEvent", inboundEvent);
            }
        }
        contractWithoutHash.put("capabilities", capabilities());
        String contract = renderContract(contractWithoutHash, Optional.empty());

        if (processingEnv.isPresent()) {
            javax.tools.FileObject resourceFile = processingEnv.orElseThrow().getFiler()
                .createResource(StandardLocation.CLASS_OUTPUT, "", CONTRACT_RESOURCE_PATH);
            preserveClassOutputRoot(ctx, resourceFile);
            try (var writer = resourceFile.openWriter()) {
                writer.write(contract);
            }
        }
    }

    /**
     * Renders a class-free schema v3 coordinator Contract for a canonical v3 polyglot application
     * (ADR-0092). Canonical type definitions omit {@code runtimeClass} so the Java execution engine
     * validates {@code TypedDurablePayload} boundaries directly against {@code CanonicalTypeCatalogue}.
     *
     * @param model normalized v3 pipeline template model
     * @param yamlConfig parsed YAML configuration carrying step kinds and connector bindings
     * @return deterministic serialized schema v3 pipeline contract JSON
     */
    public String renderPolyglotContract(PipelineTemplateConfig model, PipelineYamlConfig yamlConfig) {
        Objects.requireNonNull(model, "model must not be null");
        if (model.dialect() != org.pipelineframework.config.template.PipelineTemplateDialect.V3) {
            throw new IllegalArgumentException("Polyglot compilation requires DSL version 3");
        }
        Map<String, Object> canonicalTypes = canonicalTypes(model.typeModel(), ignored -> Optional.empty());
        if (canonicalTypes.isEmpty()) {
            throw new IllegalArgumentException("Polyglot compilation requires canonical v3 type definitions");
        }
        if (model.steps().isEmpty()) {
            throw new IllegalArgumentException("Polyglot compilation requires at least one pipeline step");
        }
        Map<String, PipelineYamlStep> rootYamlByToken = indexRootYamlSteps(yamlConfig);
        List<Map<String, Object>> steps = new ArrayList<>();
        for (int i = 0; i < model.steps().size(); i++) {
            var step = model.steps().get(i);
            PipelineYamlStep yamlStep = rootYamlByToken.get(normalizeStepToken(step.name()));
            String kind = yamlStep == null ? "internal" : yamlStep.kind();
            String cardinality = normalizePolyglotCardinality(step.cardinality());
            Map<String, Object> descriptor = logicalStep(i, step.name(), kind, cardinality,
                step.inputTypeName(), step.outputTypeName());
            if (yamlStep != null && yamlStep.inlineExpression().isPresent()) {
                descriptor.put("inlineExpression", immutableSortedMap(
                    org.pipelineframework.config.expression.PureExprCanonicalizer.toMap(
                        yamlStep.inlineExpression().orElseThrow())));
            }
            if (yamlStep != null && yamlStep.parallel().isPresent()) {
                descriptor.put("parallel", immutableSortedMap(
                    org.pipelineframework.config.parallel.ParallelContractCodec.toMap(
                        yamlStep.parallel().orElseThrow())));
            }
            if (yamlStep != null && yamlStep.operationSelection().isPresent()) {
                var sel = yamlStep.operationSelection().orElseThrow();
                var binding = yamlConfig == null || yamlConfig.connectors() == null
                    ? null
                    : yamlConfig.connectors().get(sel.using());
                Map<String, Object> connMeta = new LinkedHashMap<>();
                connMeta.put("bindingName", sel.using());
                connMeta.put("operation", sel.operation());
                connMeta.put("operationVersion", sel.operationVersion());
                if (binding != null) {
                    if (binding.provider() != null && !binding.provider().isBlank()) {
                        connMeta.put("provider", binding.provider());
                    }
                    if (binding.version() > 0) {
                        connMeta.put("bindingVersion", binding.version());
                    }
                    if (binding.config() != null && !binding.config().isEmpty()) {
                        connMeta.put("config", immutableSortedMap(binding.config()));
                    }
                }
                if (yamlStep.operationConfig() != null && !yamlStep.operationConfig().isEmpty()) {
                    connMeta.put("operationConfig", immutableSortedMap(yamlStep.operationConfig()));
                }
                descriptor.put("connector", immutableSortedMap(connMeta));
            }
            steps.add(descriptor);
        }
        String inputContract = model.inputContract() != null && !model.inputContract().isBlank()
            ? model.inputContract()
            : model.steps().getFirst().inputTypeName();
        String outputContract = model.outputContract() != null && !model.outputContract().isBlank()
            ? model.outputContract()
            : model.steps().getLast().outputTypeName();
        var metadata = contractMetadata(3, model.appName(), model.platform().name(), model.transport(),
            Optional.empty(), false, Optional.of(PipelineRuntimeMapping.Layout.MONOLITH.name()),
            steps, canonicalTypes);
        metadata.put("rootBoundary", immutableSortedMap(Map.of(
            "schemaVersion", 1,
            "inputCanonicalTypeId", inputContract,
            "outputCanonicalTypeId", outputContract)));
        metadata.put("importedDefinitions", List.of());
        metadata.put("capabilityImports", List.of());
        metadata.put("capabilities", capabilities(List.of("local", "rest")));
        return renderContract(metadata, Optional.empty());
    }

    private static String normalizePolyglotCardinality(String raw) {
        String normalized = raw == null ? "ONE_TO_ONE" : raw.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "ONE_TO_ONE", "SIDE_EFFECT" -> "ONE_TO_ONE";
            case "ONE_TO_MANY", "EXPANSION" -> "ONE_TO_MANY";
            case "MANY_TO_ONE", "REDUCTION" -> "MANY_TO_ONE";
            case "MANY_TO_MANY" -> "MANY_TO_MANY";
            default -> throw new IllegalArgumentException("Unsupported polyglot step cardinality: " + raw);
        };
    }

    private static Map<String, Object> contractMetadata(
        int schemaVersion, String pipelineId, String platform, String transport, Optional<String> module,
        boolean pluginHost, Optional<String> layout, List<Map<String, Object>> steps,
        Map<String, Object> canonicalTypes
    ) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("schemaVersion", schemaVersion);
        metadata.put("pipelineId", pipelineId);
        metadata.put("platform", platform);
        metadata.put("transport", transport);
        module.ifPresent(value -> metadata.put("module", value));
        metadata.put("pluginHost", pluginHost);
        layout.ifPresent(value -> metadata.put("runtimeLayout", value));
        metadata.put("steps", steps);
        metadata.put("canonicalTypes", canonicalTypes);
        metadata.put("canonicalCatalogFingerprint", sha256(CANONICAL_GSON.toJson(canonicalTypes)));
        return metadata;
    }

    private static String renderContract(
        Map<String, Object> metadata, Optional<Map<String, Object>> nativePolicy
    ) {
        var hashInput = new LinkedHashMap<>(metadata);
        nativePolicy.ifPresent(policy -> hashInput.put("nativeExecutionPolicy", policy));
        String contractHash = sha256(CANONICAL_GSON.toJson(hashInput));
        var result = new LinkedHashMap<String, Object>();
        result.put("schemaVersion", metadata.get("schemaVersion"));
        result.put("pipelineId", metadata.get("pipelineId"));
        result.put("contractVersion", "sha256:" + contractHash);
        result.put("contractHash", contractHash);
        result.putAll(metadata);
        return PRETTY_GSON.toJson(result);
    }

    /** Preserve the host's actual packaged-output location without new Filer resources or reads. */
    private void preserveClassOutputRoot(PipelineCompilationContext context, javax.tools.FileObject resource) {
        try {
            var uri = resource.toUri();
            if (uri == null || !"file".equalsIgnoreCase(uri.getScheme())) return;
            var root = java.nio.file.Path.of(uri);
            for (var ignored : java.nio.file.Path.of(CONTRACT_RESOURCE_PATH)) {
                if (root.getParent() == null) return;
                root = root.getParent();
            }
            context.setClassOutputRoot(java.util.Optional.of(root));
        } catch (RuntimeException unavailable) { /* Optional host metadata cannot change generation. */ }
    }

    private List<Map<String, Object>> httpPayloadBoundaries(PipelineCompilationContext ctx) {
        var pipelineTemplate = ctx.getPipelineTemplateConfig();
        if (pipelineTemplate == null) {
            return List.of();
        }
        return pipelineTemplate.httpPayloads().values().stream()
            .sorted(Comparator.comparing(PipelineHttpPayloadBoundaryConfig::name))
            .map(boundary -> {
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("name", boundary.name());
                value.put("direction", boundary.direction().name());
                value.put("route", "/tpf/payloads/" + boundary.name() + "/"
                    + boundary.direction().name().toLowerCase(Locale.ROOT));
                value.put("object", boundary.objectName());
                value.put("canonicalType", boundary.canonicalType());
                value.put("referenceField", boundary.referenceField());
                value.put("contentTypes", boundary.contentTypes());
                value.put("maxBytes", boundary.maxBytes());
                value.put("authorizationScope", boundary.authorizationScope());
                value.put("transfer", pipelineTemplate.platform() == org.pipelineframework.config.template.PipelinePlatform.FUNCTION
                    ? "DELEGATED_S3" : "DIRECT_STREAM");
                if (pipelineTemplate.platform() == org.pipelineframework.config.template.PipelinePlatform.FUNCTION) {
                    value.put("operations", boundary.direction() == PipelineHttpPayloadBoundaryConfig.Direction.UPLOAD
                        ? List.of("initiate", "part", "complete", "abort")
                        : List.of("download-capability"));
                }
                return immutableSortedMap(value);
            })
            .toList();
    }

    private boolean hasHttpPayloadBoundaries(PipelineCompilationContext ctx) {
        var pipelineTemplate = ctx.getPipelineTemplateConfig();
        return pipelineTemplate != null
            && !pipelineTemplate.httpPayloads().isEmpty();
    }

    private Map<String, Object> inboundEvent(PipelineCompilationContext ctx, PipelineYamlConfig effectiveConfig) {
        var template = ctx.getPipelineTemplateConfig();
        var event = template != null && template.input() != null ? template.input().event() : null;
        if (event == null) {
            return Map.of();
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("binding", event.using());
        value.put("eventId", event.event());
        value.put("eventVersion", event.eventVersion());
        value.put("canonicalType", event.type());
        value.put("authenticator", event.authenticator());
        event.idempotencyExtractor().ifPresent(extractor -> value.put("idempotencyExtractor", extractor));
        value.put("route", "/pipeline/events/" + event.using() + "/" + event.event());
        if (effectiveConfig != null && effectiveConfig.connectors() != null) {
            var connector = effectiveConfig.connectors().get(event.using());
            if (connector != null) {
                value.put("provider", connector.provider());
                value.put("providerVersion", connector.version());
            }
        }
        return immutableSortedMap(value);
    }

    private List<Map<String, Object>> importedDefinitions(PipelineCompilationContext ctx) {
        return ctx.getImportedPipelineDefinitions().stream()
            .sorted(Comparator.comparing(org.pipelineframework.processor.block.ImportedPipelineDefinition::qualifiedId))
            .map(this::importedDefinition)
            .toList();
    }

    private Map<String, Object> importedDefinition(
        org.pipelineframework.processor.block.ImportedPipelineDefinition definition
    ) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("qualifiedId", definition.qualifiedId());
        value.put("logicalName", definition.logicalName());
        value.put("namespace", definition.namespace());
        value.put("groupId", definition.groupId());
        value.put("artifactId", definition.artifactId());
        value.put("version", definition.version());
        value.put("resource", definition.resource());
        value.put("definitionFingerprint", definition.definitionFingerprint());
        value.put("linkedDefinitionFingerprint", definition.linkedDefinitionFingerprint());
        value.put("resolvedRequirements", definition.resolvedRequirements().stream()
            .map(this::resolvedRequirement)
            .toList());
        value.put("resolvedCallables", definition.resolvedCallables().stream()
            .map(this::resolvedCallable)
            .toList());
        return immutableSortedMap(value);
    }

    private Map<String, Object> resolvedCallable(
        org.pipelineframework.processor.block.ImportedPipelineDefinition.ResolvedBlockCallable callable
    ) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("sourceStep", callable.sourceStep());
        value.put("alias", callable.alias());
        value.put("requirement", callable.requirement());
        value.put("kind", callable.kind());
        value.put("binding", callable.binding());
        value.put("provider", callable.provider());
        value.put("providerVersion", callable.providerVersion());
        value.put("operation", callable.operation());
        value.put("operationVersion", callable.operationVersion());
        value.put("inputType", callable.input());
        value.put("outputType", callable.output());
        value.put("trustedArguments", immutableSortedMap(callable.trustedArguments()));
        if (!callable.commandIdGenerator().isBlank()) {
            value.put("commandIdGenerator", callable.commandIdGenerator());
            value.put("duplicatePolicy", callable.duplicatePolicy());
            value.put("commandPolicy", immutableSortedMap(callable.commandPolicy()));
        }
        if (!callable.connectorConfigurationDigest().isBlank()) {
            value.put("connectorConfigurationDigest", callable.connectorConfigurationDigest());
        }
        return immutableSortedMap(value);
    }

    private Map<String, Object> resolvedRequirement(
        org.pipelineframework.processor.block.ImportedPipelineDefinition.ResolvedBlockRequirement requirement
    ) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("name", requirement.name());
        value.put("kind", requirement.kind());
        value.put("binding", requirement.binding());
        value.put("provider", requirement.provider());
        value.put("providerVersion", requirement.providerVersion());
        value.put("operations", requirement.operations().stream()
            .map(operation -> immutableSortedMap(Map.of("id", operation.id(), "version", operation.version())))
            .toList());
        if (!requirement.commandIdGenerator().isBlank()) {
            value.put("commandIdGenerator", requirement.commandIdGenerator());
            value.put("duplicatePolicy", requirement.duplicatePolicy());
            value.put("commandPolicy", immutableSortedMap(requirement.commandPolicy()));
        }
        if (!requirement.connectorConfigurationDigest().isBlank()) {
            value.put("connectorConfigurationDigest", requirement.connectorConfigurationDigest());
        }
        return immutableSortedMap(value);
    }

    private Map<String, Object> canonicalTypes(PipelineCompilationContext ctx) {
        var pipelineTemplate = ctx.getPipelineTemplateConfig();
        if (pipelineTemplate == null
            || pipelineTemplate.dialect() != org.pipelineframework.config.template.PipelineTemplateDialect.V3) {
            return Map.of();
        }
        var resolver = new V3JavaTypeResolver(pipelineTemplate);
        return canonicalTypes(pipelineTemplate.typeModel(), type -> Optional.of(resolver.resolve(type)
            .map(com.squareup.javapoet.ClassName::canonicalName)
            .orElse(pipelineTemplate.basePackage() + ".domain." + type)));
    }

    private Map<String, Object> canonicalTypes(
        PipelineTemplateTypeModel model, Function<String, Optional<String>> runtimeClass
    ) {
        Map<String, Object> types = new java.util.TreeMap<>();
        for (Map.Entry<String, PipelineTemplateTypeDefinition> entry : model.definitions().entrySet()) {
            Map<String, Object> definition = definition(entry.getValue());
            String fingerprint = sha256(CANONICAL_GSON.toJson(definition));
            Map<String, Object> binding = new LinkedHashMap<>();
            binding.put("definition", definition);
            binding.put("definitionFingerprint", fingerprint);
            runtimeClass.apply(entry.getKey()).ifPresent(value -> binding.put("runtimeClass", value));
            model.contributedTypeIdentity(entry.getKey())
                .ifPresent(identity -> binding.put("contributedIdentity", identity.qualifiedName()));
            types.put(entry.getKey(), immutableSortedMap(binding));
        }
        return immutableSortedMap(types);
    }

    private Map<String, Object> definition(PipelineTemplateTypeDefinition definition) {
        Map<String, Object> encoded = new LinkedHashMap<>();
        encoded.put("id", definition.name());
        if (definition instanceof PipelineTemplateTypeDefinition.RecordType record) {
            encoded.put("kind", "record");
            List<Map<String, Object>> fields = record.fields().stream()
                .sorted(java.util.Comparator.comparing(PipelineTemplateTypeDefinition.Field::name))
                .map(this::fieldDefinition)
                .toList();
            encoded.put("fields", fields);
        } else if (definition instanceof PipelineTemplateTypeDefinition.WrapperType wrapper) {
            encoded.put("kind", "wrapper");
            encoded.put("wraps", typeExpression(wrapper.wraps()));
            var constraints = wrapper.constraints();
            constraints.minLength().ifPresent(value -> encoded.put("minLength", value));
            constraints.maxLength().ifPresent(value -> encoded.put("maxLength", value));
            constraints.pattern().ifPresent(value -> encoded.put("pattern", value));
            constraints.format().ifPresent(value -> encoded.put("format", value.name().toLowerCase(java.util.Locale.ROOT)));
            constraints.minimum().ifPresent(value -> encoded.put("minimum", value));
            constraints.minimumExclusive().ifPresent(value -> encoded.put("minimumExclusive", value));
            constraints.maximum().ifPresent(value -> encoded.put("maximum", value));
            constraints.maximumExclusive().ifPresent(value -> encoded.put("maximumExclusive", value));
            if (!constraints.allowedValues().isEmpty()) {
                encoded.put("allowedValues", constraints.allowedValues());
            }
        } else if (definition instanceof PipelineTemplateTypeDefinition.AliasType alias) {
            encoded.put("kind", "alias");
            encoded.put("target", typeExpression(alias.target()));
        } else if (definition instanceof PipelineTemplateTypeDefinition.UnionType union) {
            encoded.put("kind", "union");
            List<Map<String, Object>> variants = union.variants().values().stream()
                .sorted(java.util.Comparator.comparing(PipelineTemplateTypeDefinition.Variant::discriminator))
                .map(variant -> immutableSortedMap(Map.of(
                    "discriminator", variant.discriminator(), "payload", typeExpression(variant.payload()))))
                .toList();
            encoded.put("variants", variants);
        }
        return immutableSortedMap(encoded);
    }

    private Map<String, Object> fieldDefinition(PipelineTemplateTypeDefinition.Field field) {
        Map<String, Object> encoded = new LinkedHashMap<>();
        encoded.put("name", field.name());
        encoded.put("type", typeExpression(field.type()));
        encoded.put("presence", field.presence().name());
        encoded.put("nullability", field.nullability().name());
        if (field.repeated()) {
            encoded.put("repeated", true);
            field.constraints().minItems().ifPresent(value -> encoded.put("minItems", value));
            field.constraints().maxItems().ifPresent(value -> encoded.put("maxItems", value));
        }
        return immutableSortedMap(encoded);
    }

    private Map<String, Object> typeExpression(PipelineTemplateTypeReference reference) {
        if (reference instanceof PipelineTemplateTypeReference.Named named) {
            return immutableSortedMap(Map.of("kind", "named", "id", named.name()));
        }
        if (reference instanceof PipelineTemplateTypeReference.Scalar scalar) {
            return immutableSortedMap(Map.of("kind", "scalar", "id", scalar.name()));
        }
        if (reference instanceof PipelineTemplateTypeReference.MapType map) {
            return immutableSortedMap(Map.of(
                "kind", "map", "key", typeExpression(map.keyType()), "value", typeExpression(map.valueType())));
        }
        throw new IllegalArgumentException("Unsupported canonical type expression: " + reference);
    }

    private Map<String, Object> rootBoundary(PipelineCompilationContext ctx, PipelineCompositionDescriptor composition) {
        var template = ctx.getPipelineTemplateConfig();
        if (template == null || template.dialect() != org.pipelineframework.config.template.PipelineTemplateDialect.V3)
            return Map.of();
        String input;
        String output;
        if (composition.present()) {
            var root = composition.definition(composition.rootDefinitionId());
            input = root.inputContractId();
            output = root.outputContractId();
        } else {
            if (template.steps().isEmpty()) return Map.of();
            input = template.inputContract() == null ? template.steps().getFirst().inputTypeName() : template.inputContract();
            output = template.outputContract() == null ? template.steps().getLast().outputTypeName() : template.outputContract();
        }
        if (input == null || input.isBlank() || output == null || output.isBlank()) return Map.of();
        return immutableSortedMap(Map.of("schemaVersion", 1, "inputCanonicalTypeId", input, "outputCanonicalTypeId", output));
    }

    private List<Map<String, Object>> stepDescriptors(PipelineCompilationContext ctx) {
        PipelineYamlConfig config = loadPipelineConfig(ctx);
        Map<String, Map<String, PipelineYamlStep>> yamlByDefinition = indexYamlStepsByDefinition(config);
        List<PipelineStepModel> orderedModels = orderModels(ctx.getStepModels(), config);
        List<Map<String, Object>> descriptors = new ArrayList<>();
        for (int i = 0; i < orderedModels.size(); i++) {
            PipelineStepModel model = orderedModels.get(i);
            String definitionId = model.definition() == null ? "$root" : model.definition().logicalId();
            Map<String, PipelineYamlStep> ownedYamlSteps = yamlByDefinition.getOrDefault(definitionId, Map.of());
            PipelineYamlStep yamlStep = ownedYamlSteps.get(matchedStepToken(model, ownedYamlSteps.keySet()));
            Map<String, Object> descriptor = logicalStep(i,
                yamlStep == null ? stripTrailingService(model.generatedName()) : yamlStep.name(),
                inferKind(model),
                yamlStep == null ? cardinality(model.streamingShape()) : yamlStep.cardinality(),
                typeId(model.inputMapping().domainType()),
                model.deferredCompletionSelection()
                    .map(selection -> typeId(selection.finalOutputType()))
                    .orElseGet(() -> typeId(model.outputMapping().domainType())));
            descriptor.put("runtimeClass", runtimeClass(model, ctx));
            String clientClass = clientClass(model, ctx);
            if (clientClass != null) {
                descriptor.put("clientClass", clientClass);
            }
            if (yamlStep != null && yamlStep.paging().isPresent()) {
                descriptor.put("paging", Map.of(
                    "maxRecords", yamlStep.paging().orElseThrow().maxRecords()));
            }
            if (yamlStep != null && yamlStep.inlineExpression().isPresent()) {
                descriptor.put("inlineExpression", immutableSortedMap(
                    org.pipelineframework.config.expression.PureExprCanonicalizer.toMap(
                        yamlStep.inlineExpression().orElseThrow())));
            }
            if (yamlStep != null && yamlStep.parallel().isPresent()) {
                descriptor.put("parallel", immutableSortedMap(
                    org.pipelineframework.config.parallel.ParallelContractCodec.toMap(
                        yamlStep.parallel().orElseThrow())));
            }
            model.deferredCompletionSelection().ifPresent(selection ->
                descriptor.put("deferredCompletion", deferredCompletion(model, selection, ctx)));
            descriptors.add(descriptor);
        }
        return descriptors;
    }

    private static Map<String, Object> logicalStep(
        int index, String authoredName, String kind, String cardinality, String inputTypeId, String outputTypeId
    ) {
        var descriptor = new LinkedHashMap<String, Object>();
        descriptor.put("index", index);
        descriptor.put("authoredName", authoredName);
        descriptor.put("kind", kind);
        descriptor.put("cardinality", cardinality);
        descriptor.put("inputTypeId", inputTypeId);
        descriptor.put("outputTypeId", outputTypeId);
        return descriptor;
    }

    private static Map<String, Object> immutableSortedMap(Map<String, ?> values) {
        Map<String, Object> sorted = new LinkedHashMap<>();
        values.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> sorted.put(entry.getKey(), immutableCanonicalValue(entry.getValue())));
        return Collections.unmodifiableMap(sorted);
    }

    private static Object immutableCanonicalValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            map.forEach((key, nested) -> normalized.put(Objects.toString(key), nested));
            return immutableSortedMap(normalized);
        }
        if (value instanceof List<?> list) {
            return list.stream().map(PipelineContractMetadataGenerator::immutableCanonicalValue).toList();
        }
        return value;
    }

    private String resolvePipelineId(PipelineCompilationContext ctx) {
        var pipelineTemplate = ctx.getPipelineTemplateConfig();
        PipelineYamlConfig config = loadPipelineConfig(ctx);
        if (config != null && config.basePackage() != null && !config.basePackage().isBlank()) {
            return config.basePackage();
        }
        if (pipelineTemplate != null
            && pipelineTemplate.basePackage() != null
            && !pipelineTemplate.basePackage().isBlank()) {
            return pipelineTemplate.basePackage();
        }
        if (ctx.getModuleName() != null && !ctx.getModuleName().isBlank()) {
            return ctx.getModuleName();
        }
        return "local-pipeline";
    }

    private PipelineYamlConfig loadPipelineConfig(PipelineCompilationContext ctx) {
        if (ctx.getEffectivePipelineConfig() != null) {
            return ctx.getEffectivePipelineConfig();
        }
        Optional<Path> configPath = resolvePipelineConfigPath(ctx);
        if (configPath.isEmpty()) {
            return null;
        }
        var options = processingEnv.map(ProcessingEnvironment::getOptions).orElseGet(Map::of);
        var loader = new PipelineYamlConfigLoader(options::get, System::getenv);
        return loader.load(configPath.get());
    }

    private Optional<Path> resolvePipelineConfigPath(PipelineCompilationContext ctx) {
        var options = processingEnv.map(ProcessingEnvironment::getOptions).orElseGet(Map::of);
        String explicit = options.get("pipeline.config");
        if (explicit != null && !explicit.isBlank()) {
            Path explicitPath = Path.of(explicit.trim());
            if (!explicitPath.isAbsolute()) {
                if (ctx.getModuleDir() == null) {
                    LOGGER.warning("pipeline.config provided as relative path but moduleDir is null: " + explicit);
                    return Optional.empty();
                }
                explicitPath = ctx.getModuleDir().resolve(explicitPath).normalize();
            }
            if (Files.exists(explicitPath)) {
                return Optional.of(explicitPath);
            }
            LOGGER.warning("pipeline.config path not found: " + explicitPath);
        }
        if (ctx.getModuleDir() == null) {
            return Optional.empty();
        }
        return new PipelineYamlConfigLocator().locate(ctx.getModuleDir());
    }

    private static Map<String, PipelineYamlStep> indexRootYamlSteps(PipelineYamlConfig config) {
        if (config == null || config.steps() == null) {
            return Map.of();
        }
        Map<String, PipelineYamlStep> indexed = new LinkedHashMap<>();
        for (PipelineYamlStep step : config.steps()) {
            if (step == null || step.name() == null) {
                continue;
            }
            indexed.put(normalizeStepToken(step.name()), step);
        }
        return indexed;
    }

    private static Map<String, Map<String, PipelineYamlStep>> indexYamlStepsByDefinition(PipelineYamlConfig config) {
        if (config == null) {
            return Map.of();
        }
        Map<String, Map<String, PipelineYamlStep>> byDefinition = new LinkedHashMap<>();
        byDefinition.put("$root", indexRootYamlSteps(config));
        config.localPipelines().forEach((defName, defSteps) -> {
            if (defName == null || defSteps == null) {
                return;
            }
            Map<String, PipelineYamlStep> localIndexed = new LinkedHashMap<>();
            for (PipelineYamlStep step : defSteps) {
                if (step == null || step.name() == null) {
                    continue;
                }
                localIndexed.put(normalizeStepToken(step.name()), step);
            }
            byDefinition.put(defName, localIndexed);
        });
        return byDefinition;
    }

    private static List<PipelineStepModel> orderModels(List<PipelineStepModel> models, PipelineYamlConfig config) {
        if (config == null || config.steps() == null || config.steps().isEmpty()) {
            return models.stream().filter(model -> !model.sideEffect()).toList();
        }
        Map<String, Map<String, PipelineYamlStep>> yamlByDefinition = indexYamlStepsByDefinition(config);
        Map<String, PipelineStepModel> byDefinitionAndToken = new LinkedHashMap<>();
        for (PipelineStepModel model : models) {
            if (model.sideEffect()) {
                continue;
            }
            String defId = model.definition() == null ? "$root" : model.definition().logicalId();
            Set<String> ownedTokens = yamlByDefinition.getOrDefault(defId, Map.of()).keySet();
            byDefinitionAndToken.put(defId + "::" + matchedStepToken(model, ownedTokens), model);
        }
        List<PipelineStepModel> ordered = new ArrayList<>();
        Set<PipelineStepModel> added = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        Set<String> addedKeys = new java.util.LinkedHashSet<>();
        for (PipelineYamlStep step : config.steps()) {
            if (step == null || step.name() == null) {
                continue;
            }
            String key = "$root::" + normalizeStepToken(step.name());
            PipelineStepModel model = byDefinitionAndToken.get(key);
            if (model != null && added.add(model)) {
                ordered.add(model);
                addedKeys.add(key);
            }
        }
        for (PipelineStepModel model : models) {
            String defId = model.definition() == null ? "$root" : model.definition().logicalId();
            Set<String> ownedTokens = yamlByDefinition.getOrDefault(defId, Map.of()).keySet();
            String key = defId + "::" + matchedStepToken(model, ownedTokens);
            if (!model.sideEffect() && !addedKeys.contains(key) && added.add(model)) {
                ordered.add(model);
                addedKeys.add(key);
            }
        }
        return ordered;
    }

    private static String matchedStepToken(PipelineStepModel model, Set<String> authoredTokens) {
        String token = normalizeStepToken(stepTokenFromModel(model));
        if (authoredTokens.contains(token)) {
            return token;
        }
        // Generated-name aliases only apply when no authored step owns the primary token.
        String generatedToken = normalizeStepToken(stripTrailingService(model.generatedName()));
        if (authoredTokens.contains(generatedToken)) {
            return generatedToken;
        }
        String serviceToken = normalizeStepToken(model.serviceName());
        return authoredTokens.contains(serviceToken) ? serviceToken : token;
    }

    private static Map<String, Object> capabilities() {
        return capabilities(List.of("local", "rest", "grpc", "sqs"));
    }

    private static Map<String, Object> capabilities(List<String> protocols) {
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("localTransitionExecution", true);
        capabilities.put("transitionWorkerProtocols", protocols);
        return capabilities;
    }

    private static String inferKind(PipelineStepModel model) {
        if (model.enabledTargets().contains(GenerationTarget.COMMAND_CLIENT_STEP)) {
            return "command";
        }
        if (model.enabledTargets().contains(GenerationTarget.QUERY_CLIENT_STEP)) {
            return "query";
        }
        if (model.enabledTargets().contains(GenerationTarget.EXPRESSION_STEP)) {
            return "expression";
        }
        if (model.enabledTargets().contains(GenerationTarget.PARALLEL_JOIN_STEP)) {
            return "parallel";
        }
        return "internal";
    }

    private static String cardinality(StreamingShape shape) {
        return switch (shape) {
            case UNARY_UNARY -> "ONE_TO_ONE";
            case UNARY_STREAMING -> "ONE_TO_MANY";
            case STREAMING_UNARY -> "MANY_TO_ONE";
            case STREAMING_STREAMING -> "MANY_TO_MANY";
        };
    }

    private static String runtimeClass(PipelineStepModel model, PipelineCompilationContext ctx) {
        if (model.enabledTargets().contains(GenerationTarget.DEFERRED_COMPLETION_STEP)) {
            return clientClass(model, ctx);
        }
        return model.serviceClassName() == null ? null : model.serviceClassName().canonicalName();
    }

    private static String clientClass(PipelineStepModel model, PipelineCompilationContext ctx) {
        if (RuntimeStepClassNames.usesGeneratedClient(model, false)) {
            return ClientStepClassNames.className(
                model, Objects.requireNonNullElse(ctx.getTransportMode(), PipelineTransport.GRPC));
        }
        return model.enabledTargets().contains(GenerationTarget.LOCAL_CLIENT_STEP)
            ? ClientStepClassNames.className(model, PipelineTransport.LOCAL)
            : null;
    }

    private static Map<String, Object> deferredCompletion(
        PipelineStepModel model,
        org.pipelineframework.processor.ir.DeferredCompletionSelection completion,
        PipelineCompilationContext ctx
    ) {
        Map<String, Object> value = new LinkedHashMap<>();
        ctx.awaitRuntimeDescriptor(model).ifPresent(descriptor -> {
            var facts = new LinkedHashMap<>(descriptor);
            String runtimeStep = clientClass(model, ctx);
            if ("$root".equals(model.definition().logicalId())) {
                int index = runtimeStep == null ? -1 : ctx.physicalRootOrder().indexOf(runtimeStep);
                if (index >= 0) facts.put("positions", List.of(Map.of("stepIndex", index)));
            } else {
                var positions = ctx.generatedInvocationOrders().stream()
                    .filter(order -> order.definitionId().equals(model.definition().logicalId()))
                    .filter(order -> runtimeStep != null && order.order().contains(runtimeStep))
                    .map(order -> Map.<String, Object>of("definitionId", order.definitionId(),
                        "callsiteId", order.callsiteId(), "invocationClass", order.invocationClass(), "stepIndex", order.order().indexOf(runtimeStep))).distinct().toList();
                if (!positions.isEmpty()) facts.put("positions", positions);
            }
            value.put("runtimeStepId", model.serviceName());
            value.put("runtimeDescriptor", facts);
        });
        value.put("operationOutputTypeId", typeId(model.outputMapping().domainType()));
        value.put("finalOutputTypeId", typeId(completion.finalOutputType()));
        value.put("timeout", completion.timeout().toString());
        value.put("idempotencyKeyFields", completion.idempotencyKeyFields());
        value.put("correlationStrategy", completion.correlationStrategy());
        completion.branchSelection().ifPresent(branch -> {
            value.put("branchSelection", Map.of("accepts", List.of(branch.requestCanonicalType()),
                "output", branch.completionCanonicalType(), "requestTypeId", typeId(branch.requestType()),
                "completionTypeId", typeId(branch.completionType())));
            value.put("completionPayloadTypeId", typeId(branch.completionType()));
        });
        completion.callback().ifPresent(callback -> {
            value.put("mode", completion.mode().name());
            if (completion.acknowledgementAwareCompletion()) {
                value.put("commandCompletionMode", "ACKNOWLEDGEMENT_REQUIRED");
                value.put("commandAcknowledgementTypeId", typeId(model.outboundDomainType()));
            }
            var operation = callback.operation();
            Map<String, Object> callbackMetadata = new LinkedHashMap<>();
            callbackMetadata.put("name", callback.descriptor().id());
            callbackMetadata.put("binding", operation.binding().value());
            callbackMetadata.put("provider", operation.operation().providerId().value());
            callbackMetadata.put("providerVersion", operation.providerMajorVersion());
            callbackMetadata.put("operation", operation.operation().operationId());
            callbackMetadata.put("operationVersion", operation.operation().majorVersion());
            callbackMetadata.put("required", callback.descriptor().required());
            callbackMetadata.put("contextType", typeId(model.inputMapping().domainType()));
            callback.endpointResolver().ifPresent(resolver ->
                callbackMetadata.put("endpointResolver", resolver.canonicalName()));
            callbackMetadata.put("authenticator", callback.authenticator().canonicalName());
            value.put("callback", immutableSortedMap(callbackMetadata));
        });
        value.put("transportType", completion.transportType());
        Map<String, Object> canonicalTransportConfig = immutableSortedMap(completion.transportConfig());
        value.put("transportConfigFingerprint", sha256(CANONICAL_GSON.toJson(canonicalTransportConfig)));
        completion.completionPayloadType().ifPresent(type -> value.put("completionPayloadTypeId", typeId(type)));
        completion.completionProjector().ifPresent(projector -> value.put("completionProjector", projector.canonicalName()));
        value.put("fingerprint", sha256(CANONICAL_GSON.toJson(immutableSortedMap(value))));
        return immutableSortedMap(value);
    }

    private static String typeId(TypeName typeName) {
        return typeName == null ? null : typeName.toString();
    }

    private static String stripTrailingService(String value) {
        if (value == null) {
            return "";
        }
        return value.endsWith("Service") ? value.substring(0, value.length() - "Service".length()) : value;
    }

    private static String stepTokenFromModel(PipelineStepModel model) {
        Optional<String> authored = model.connectorOperationSelection()
            .map(selection -> selection.authoredStepName())
            .or(() -> model.dynamicOperationSelection().map(selection -> selection.authoredStepName()));
        if (authored.isPresent()) {
            return authored.orElseThrow();
        }
        String token = stripTrailingService(model.generatedName());
        return token.startsWith("Process") && token.length() > "Process".length()
            ? token.substring("Process".length())
            : token;
    }

    private static String normalizeStepToken(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("[^A-Za-z0-9]", "").toLowerCase(java.util.Locale.ROOT);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String sha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("Unable to compute pipeline bundle hash", e);
        }
    }
}
