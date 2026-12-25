package org.pipelineframework.processor.phase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;
import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.TypeName;
import org.jboss.logging.Logger;
import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.PipelineCompilationPhase;
import org.pipelineframework.processor.StepDefinitionWriter;
import org.pipelineframework.processor.ir.*;
import org.pipelineframework.processor.mapping.PipelineRuntimeMapping;
import org.pipelineframework.tpl.TplCompilerFrontend;
import org.pipelineframework.processor.renderer.*;
import org.pipelineframework.processor.util.OrchestratorClientPropertiesGenerator;
import org.pipelineframework.processor.util.CheckpointHandoffMetadataGenerator;
import org.pipelineframework.processor.util.ConnectorBindingMetadataGenerator;
import org.pipelineframework.processor.util.PipelineBranchingMetadataGenerator;
import org.pipelineframework.processor.util.PipelineContractMetadataGenerator;
import org.pipelineframework.processor.util.PipelineOrderMetadataGenerator;
import org.pipelineframework.processor.util.PipelinePlatformMetadataGenerator;
import org.pipelineframework.processor.util.PipelineTelemetryMetadataGenerator;
import org.pipelineframework.processor.util.ReadQueryDescriptorGenerator;
import org.pipelineframework.processor.util.RoleMetadataGenerator;

/**
 * Generates artifacts by iterating over GenerationTargets and delegating to PipelineRenderer implementations.
 * This phase reads semantic models, bindings, and GenerationContext from the compilation context
 * and delegates to the appropriate renderers.
 * <p>
 * This phase contains no JavaPoet logic, no decisions, and no binding construction.
 */
public class PipelineGenerationPhase implements PipelineCompilationPhase {

    private static final Logger LOG = Logger.getLogger(PipelineGenerationPhase.class);
    private static final String ORCHESTRATOR_BINDING_KEY = "orchestrator";
    private static final String SERVICE_SUFFIX = "Service";
    private final GenerationPathResolver generationPathResolver;
    private final ProtobufParserService protobufParserService;
    private final SideEffectBeanService sideEffectBeanService;
    private final StepArtifactGenerationService stepArtifactGenerationService;
    private final ObjectIoGenerationService objectIoGenerationService;
    private final GenerationPolicy generationPolicy;

    /**
     * Creates a new PipelineGenerationPhase.
     */
    public PipelineGenerationPhase() {
        this(new GenerationPathResolver(), new GenerationPolicy());
    }

    PipelineGenerationPhase(GenerationPathResolver generationPathResolver, GenerationPolicy generationPolicy) {
        this.generationPathResolver = Objects.requireNonNull(generationPathResolver, "generationPathResolver");
        this.generationPolicy = Objects.requireNonNull(generationPolicy, "generationPolicy");
        this.sideEffectBeanService = new SideEffectBeanService(generationPathResolver);
        this.protobufParserService = new ProtobufParserService(generationPathResolver);
        this.stepArtifactGenerationService = new StepArtifactGenerationService(
            generationPathResolver, generationPolicy, sideEffectBeanService);
        this.objectIoGenerationService = new ObjectIoGenerationService(generationPathResolver, generationPolicy);
    }

    @Override
    public String name() {
        return "Pipeline Generation Phase";
    }

    /**
         * Generates pipeline source artifacts and metadata for all configured step models and the orchestrator.
         *
         * <p>Produces per-step artifacts (gRPC services, REST resources, client classes, side-effect beans), optionally
         * generates protobuf parsers when applicable, and writes role, platform, and orchestrator-related metadata.</p>
         *
         * @param ctx the compilation context containing step models, renderer bindings, descriptor set, environment, and settings
         * @throws Exception if an unrecoverable generation error occurs that cannot be handled locally
         */
    @Override
    public void execute(PipelineCompilationContext ctx) throws Exception {
        var pipelineTemplate = ctx.getPipelineTemplateConfig();
        generationPathResolver.resetGeneratedSourcesRoot(ctx);

        // Get the bindings map from the context
        Map<String, Object> bindingsMap = ctx.getRendererBindings();

        // Initialize renderers
        GrpcServiceAdapterRenderer grpcRenderer = new GrpcServiceAdapterRenderer(GenerationTarget.GRPC_SERVICE);
        PipelineRenderer<GrpcBinding> clientRenderer =
            new org.pipelineframework.processor.renderer.ClientStepRenderer(GenerationTarget.CLIENT_STEP);
        PipelineRenderer<LocalBinding> localClientRenderer =
            new org.pipelineframework.processor.renderer.LocalClientStepRenderer();
        PipelineRenderer<RestBinding> restClientRenderer = new RestClientStepRenderer();
        PipelineRenderer<RestBinding> restRenderer = new RestResourceRenderer();
        RestFunctionHandlerRenderer restFunctionHandlerRenderer = new RestFunctionHandlerRenderer();
        BlockingReactiveBridgeRenderer blockingReactiveBridgeRenderer = new BlockingReactiveBridgeRenderer();
        RemoteOperatorAdapterRenderer remoteOperatorAdapterRenderer = new RemoteOperatorAdapterRenderer();
        DeferredCompletionStepRenderer awaitClientStepRenderer = new DeferredCompletionStepRenderer();
        CommandClientStepRenderer commandClientStepRenderer = new CommandClientStepRenderer();
        QueryClientStepRenderer queryClientStepRenderer = new QueryClientStepRenderer();
        OrchestratorGrpcRenderer orchestratorGrpcRenderer = new OrchestratorGrpcRenderer();
        OrchestratorRestResourceRenderer orchestratorRestRenderer = new OrchestratorRestResourceRenderer();
        AbstractOrchestratorFunctionHandlerRenderer orchestratorFunctionHandlerRenderer =
            FunctionHandlerRendererFactory.createOrchestratorRenderer(ctx.getRendererProfile());
        AwsDurableInputDecoderRenderer awsDurableInputDecoderRenderer = new AwsDurableInputDecoderRenderer();
        OrchestratorCliRenderer orchestratorCliRenderer = new OrchestratorCliRenderer();
        OrchestratorIngestClientRenderer orchestratorIngestClientRenderer = new OrchestratorIngestClientRenderer();
        CheckpointPublicationDescriptorRenderer checkpointPublicationDescriptorRenderer =
            new CheckpointPublicationDescriptorRenderer();
        CheckpointSubscriptionHandlerRenderer checkpointSubscriptionHandlerRenderer =
            new CheckpointSubscriptionHandlerRenderer();
        ExternalAdapterRenderer externalAdapterRenderer = new ExternalAdapterRenderer(GenerationTarget.EXTERNAL_ADAPTER);
        ObjectIngestInputAdapterRenderer objectIngestInputAdapterRenderer = new ObjectIngestInputAdapterRenderer();
        ObjectSelectionMapperRenderer objectSelectionMapperRenderer = new ObjectSelectionMapperRenderer();
        TerminalOutputAdapterRenderer terminalOutputAdapterRenderer = new TerminalOutputAdapterRenderer();

        // Initialize role metadata generator
        RoleMetadataGenerator roleMetadataGenerator = new RoleMetadataGenerator(ctx.getProcessingEnv());
        PipelinePlatformMetadataGenerator platformMetadataGenerator =
            new PipelinePlatformMetadataGenerator(ctx.getProcessingEnv());

        // Get the cache key generator
        ClassName cacheKeyGenerator = resolveCacheKeyGenerator(ctx).orElse(null);

        DescriptorProtos.FileDescriptorSet descriptorSet = ctx.getDescriptorSet();
        objectIoGenerationService.generateObjectSelectionMapper(
            ctx,
            objectSelectionMapperRenderer,
            roleMetadataGenerator,
            cacheKeyGenerator,
            descriptorSet);
        generateCheckpointBoundaryArtifacts(
            ctx,
            checkpointPublicationDescriptorRenderer,
            checkpointSubscriptionHandlerRenderer,
            roleMetadataGenerator,
            cacheKeyGenerator,
            descriptorSet);
        objectIoGenerationService.generateObjectIngestInputAdapter(
            ctx,
            objectIngestInputAdapterRenderer,
            roleMetadataGenerator,
            cacheKeyGenerator,
            descriptorSet);
        if (pipelineTemplate != null
            && !pipelineTemplate.httpPayloads().isEmpty()) {
            try {
                new HttpPayloadBoundaryRenderer().render(pipelineTemplate,
                    generationPathResolver.resolveRoleOutputDir(ctx, DeploymentRole.PIPELINE_SERVER))
                    .forEach(className -> roleMetadataGenerator.recordClassWithRole(
                        className, DeploymentRole.PIPELINE_SERVER.name()));
            } catch (IOException failure) {
                ctx.getCompilerDiagnostics().error("Failed to generate HTTP payload boundary: " + failure.getMessage());
                throw failure;
            }
        }

        if (ctx.getStepModels().isEmpty() && !ctx.isOrchestratorGenerated()) {
            try {
                roleMetadataGenerator.writeRoleMetadata();
            } catch (IOException e) {
                ctx.getCompilerDiagnostics().warning(
                    "Failed to write role metadata: " + e.getMessage());
            }
            try {
                platformMetadataGenerator.writePlatformMetadata(ctx);
            } catch (IOException e) {
                ctx.getCompilerDiagnostics().warning(
                    "Failed to write platform metadata: " + e.getMessage());
            }
            if (pipelineTemplate != null
                && !pipelineTemplate.httpPayloads().isEmpty()) {
                new PipelineContractMetadataGenerator(ctx.getProcessingEnv()).writePipelineContract(ctx);
            }
            writeReadQueriesDescriptor(ctx);
            return;
        }

        Set<String> generatedSideEffectBeans = new HashSet<>();
        Set<String> enabledAspects = computeEnabledAspects(ctx);

        // Generate artifacts for each step model
        for (int stepIndex = 0; stepIndex < ctx.getStepModels().size(); stepIndex++) {
            PipelineStepModel model = ctx.getStepModels().get(stepIndex);
            // Check if this is a delegation step
            String bindingKey = model.rendererBindingKey();
            Object externalAdapterBindingObj = bindingsMap.get(bindingKey + "_external_adapter");
            ExternalAdapterBinding externalAdapterBinding = null;
            if (externalAdapterBindingObj instanceof ExternalAdapterBinding) {
                externalAdapterBinding = (ExternalAdapterBinding) externalAdapterBindingObj;
            } else if (externalAdapterBindingObj != null) {
                LOG.warnf("Invalid binding type for '%s_external_adapter': expected ExternalAdapterBinding but got %s",
                    model.serviceName(), externalAdapterBindingObj.getClass().getName());
            }
            
            if (externalAdapterBinding != null) {
                // For delegation steps, generate the external adapter instead of regular artifacts
                // Use the deployment role from the model to determine output directory
                org.pipelineframework.processor.ir.DeploymentRole adapterRole = model.deploymentRole() != null
                    ? model.deploymentRole()
                    : org.pipelineframework.processor.ir.DeploymentRole.PIPELINE_SERVER;
                try {
                    externalAdapterRenderer.render(
                        externalAdapterBinding,
                        createExternalAdapterGenerationContext(
                            ctx,
                            adapterRole,
                            enabledAspects,
                            cacheKeyGenerator,
                            descriptorSet));
                    String externalAdapterClassName = model.servicePackage() + ".pipeline."
                        + ExternalAdapterRenderer.getExternalAdapterClassName(model);
                    roleMetadataGenerator.recordClassWithRole(externalAdapterClassName, adapterRole.name());
                } catch (IOException e) {
                    ctx.getCompilerDiagnostics().error(
                        "Failed to generate external adapter for '" + model.serviceName() + "': " + e.getMessage());
                }
                continue;
            }

            // Get the bindings for this model (for non-delegation steps)
            String grpcBindingKey = bindingKey + "_grpc";
            String restBindingKey = bindingKey + "_rest";
            String localBindingKey = bindingKey + "_local";

            Object grpcBindingObj = bindingsMap.get(grpcBindingKey);
            Object restBindingObj = bindingsMap.get(restBindingKey);
            Object localBindingObj = bindingsMap.get(localBindingKey);

            GrpcBinding grpcBinding = null;
            if (grpcBindingObj instanceof GrpcBinding value) {
                grpcBinding = value;
            } else if (grpcBindingObj != null) {
                LOG.warnf("Invalid binding type for '%s': expected GrpcBinding but got %s",
                    grpcBindingKey, grpcBindingObj.getClass().getName());
            }

            RestBinding restBinding = null;
            if (restBindingObj instanceof RestBinding value) {
                restBinding = value;
            } else if (restBindingObj != null) {
                LOG.warnf("Invalid binding type for '%s': expected RestBinding but got %s",
                    restBindingKey, restBindingObj.getClass().getName());
            }

            LocalBinding localBinding = null;
            if (localBindingObj instanceof LocalBinding value) {
                localBinding = value;
            } else if (localBindingObj != null) {
                LOG.warnf("Invalid binding type for '%s': expected LocalBinding but got %s",
                    localBindingKey, localBindingObj.getClass().getName());
            }

            // Generate artifacts based on enabled targets
            generateArtifacts(
                ctx,
                model,
                stepIndex,
                grpcBinding,
                restBinding,
                localBinding,
                generatedSideEffectBeans,
                enabledAspects,
                descriptorSet,
                cacheKeyGenerator,
                roleMetadataGenerator,
                grpcRenderer,
                clientRenderer,
                localClientRenderer,
                restClientRenderer,
                restRenderer,
                restFunctionHandlerRenderer,
                    blockingReactiveBridgeRenderer,
                    remoteOperatorAdapterRenderer,
                    awaitClientStepRenderer,
                    commandClientStepRenderer,
                    queryClientStepRenderer);
        }

        if (ctx.isTransportModeGrpc() && descriptorSet != null) {
            protobufParserService.generateProtobufParsers(ctx, descriptorSet);
        }

        objectIoGenerationService.generateObjectPublishTerminalAdapter(
            ctx,
            terminalOutputAdapterRenderer,
            roleMetadataGenerator,
            cacheKeyGenerator,
            descriptorSet);

        // Generate orchestrator artifacts if needed
        if (ctx.isOrchestratorGenerated()) {
            OrchestratorBinding orchestratorBinding = (OrchestratorBinding) bindingsMap.get(ORCHESTRATOR_BINDING_KEY);
            if (orchestratorBinding != null) {
                generateOrchestratorServer(
                    ctx,
                    descriptorSet,
                    orchestratorBinding.generateCli(),
                    orchestratorGrpcRenderer,
                    orchestratorRestRenderer,
                    orchestratorFunctionHandlerRenderer,
                    orchestratorCliRenderer,
                    orchestratorIngestClientRenderer,
                    roleMetadataGenerator,
                    cacheKeyGenerator
                );
                generateAwsDurableInputDecoder(
                    ctx, orchestratorBinding, awsDurableInputDecoderRenderer, roleMetadataGenerator,
                    cacheKeyGenerator, descriptorSet);
            }
        }

        if (ctx.isOrchestratorGenerated() && ctx.isTransportModeRest()
            && enabledAspects.contains("cache")
            && pipelineTemplate != null
            && pipelineTemplate.dialect() == org.pipelineframework.config.template.PipelineTemplateDialect.V3) {
            var role = DeploymentRole.ORCHESTRATOR_CLIENT;
            boolean generated = new CanonicalRestCacheReaderRenderer().render(pipelineTemplate, Jsr269GenerationContext.create(
                ctx.getProcessingEnv(), resolveRoleOutputDir(ctx, role), role, enabledAspects,
                cacheKeyGenerator, descriptorSet, org.pipelineframework.processor.ir.PipelineTransport.REST,
                pipelineTemplate.basePackage(), null, true, java.util.Optional.of(pipelineTemplate.typeModel())));
            if (generated) {
                roleMetadataGenerator.recordClassWithRole(pipelineTemplate.basePackage() + ".transport.generated."
                    + CanonicalRestCacheReaderRenderer.CLASS_NAME, role.name());
            }
        }

        if (ctx.getResolvedPipelineDefinitionGraph().isPresent()
            && (ctx.isTransportModeLocal() || ctx.getPlacementModel().hasLocalInvocations())) {
            new LocalPipelineInvocationRenderer().render(
                ctx,
                generationPathResolver.resolveRoleOutputDir(ctx, DeploymentRole.ORCHESTRATOR_CLIENT));
            for (var invocation : ctx.generatedInvocationOrders()) {
                roleMetadataGenerator.recordClassWithRole(
                    invocation.invocationClass(),
                    DeploymentRole.ORCHESTRATOR_CLIENT.name());
            }
        }
        registerMonolithSources(ctx);
        // Write role metadata
        try {
            roleMetadataGenerator.writeRoleMetadata();
        } catch (IOException e) {
            ctx.getCompilerDiagnostics().warning(
                "Failed to write role metadata: " + e.getMessage());
        }
        try {
            platformMetadataGenerator.writePlatformMetadata(ctx);
        } catch (IOException e) {
            ctx.getCompilerDiagnostics().warning(
                "Failed to write platform metadata: " + e.getMessage());
        }
        try {
            PipelineOrderMetadataGenerator orderMetadataGenerator =
                new PipelineOrderMetadataGenerator(ctx.getProcessingEnv());
            orderMetadataGenerator.writeOrderMetadata(ctx);
            PipelineBranchingMetadataGenerator branchingMetadataGenerator =
                new PipelineBranchingMetadataGenerator(ctx.getProcessingEnv());
            branchingMetadataGenerator.writeBranchingMetadata(ctx);
            PipelineContractMetadataGenerator contractMetadataGenerator =
                new PipelineContractMetadataGenerator(ctx.getProcessingEnv());
            contractMetadataGenerator.writePipelineContract(ctx);
            writeReadQueriesDescriptor(ctx);
            if (ctx.getProcessingEnv() != null) {
                ConnectorBindingMetadataGenerator connectorBindingMetadataGenerator =
                    new ConnectorBindingMetadataGenerator(ctx.getProcessingEnv());
                connectorBindingMetadataGenerator.writeMetadata(ctx);
            }
            if (ctx.getProcessingEnv() != null) {
                PipelineTelemetryMetadataGenerator telemetryMetadataGenerator =
                    new PipelineTelemetryMetadataGenerator(ctx.getProcessingEnv());
                telemetryMetadataGenerator.writeTelemetryMetadata(ctx);
            }
            if (ctx.isOrchestratorGenerated()) {
                CheckpointHandoffMetadataGenerator handoffMetadataGenerator =
                    new CheckpointHandoffMetadataGenerator(ctx.getProcessingEnv());
                handoffMetadataGenerator.writeHandoffMetadata(ctx);
                OrchestratorClientPropertiesGenerator clientPropertiesGenerator =
                    new OrchestratorClientPropertiesGenerator(ctx.getProcessingEnv());
                clientPropertiesGenerator.writeClientProperties(ctx);
            }
        } catch (IOException e) {
            ctx.getCompilerDiagnostics().warning(
                "Failed to write orchestrator metadata: " + e.getMessage());
        }

        // Write step definitions for Quarkus build step consumption
        if (ctx.getProcessingEnv() == null) {
            LOG.warn("Skipping step definition writing because ProcessingEnvironment is null");
            return;
        }
        try {
            StepDefinitionWriter stepDefinitionWriter = new StepDefinitionWriter(ctx.getProcessingEnv().getFiler());
            stepDefinitionWriter.write(ctx.getStepModels());
        } catch (IOException e) {
            ctx.getCompilerDiagnostics().warning(
                "Failed to write step definitions: " + e.getMessage());
        }
    }

    private void writeReadQueriesDescriptor(PipelineCompilationContext ctx) {
        if (ctx == null || ctx.getProcessingEnv() == null
            || ctx.isDeferReadQueriesToFinalRound()
            || ctx.getSourceInventory() == null
            || ctx.getSourceInventory().readQueryElements().isEmpty()) {
            return;
        }
        try {
            new ReadQueryDescriptorGenerator(ctx.getProcessingEnv()).writeReadQueries(ctx);
        } catch (IOException e) {
            ctx.getCompilerDiagnostics().error(
                "Failed to write read-queries descriptor: " + e.getMessage());
        }
    }

    /**
     * Register a standalone TPL Lambda's generated classes for the next javac round.
     * Builds selecting explicit role output directories compile those directories themselves.
     */
    private void registerMonolithSources(PipelineCompilationContext ctx) throws IOException {
        var options = ctx.getCompilerOptions().asMap();
        boolean usesRoleDirectories = java.util.stream.Stream.of("pipeline.generatedSourcesDir", "pipeline.generatedSourcesRoot")
            .map(options::get)
            .anyMatch(value -> value != null && !value.isBlank());
        if (ctx.getProcessingEnv() == null || !ctx.isOrchestratorGenerated() || !ctx.isPlatformModeFunction()
            || ctx.getRuntimeMapping() == null || ctx.getRuntimeMapping().layout() != PipelineRuntimeMapping.Layout.MONOLITH
            || ctx.getOriginalPipelineConfig().filter(TplCompilerFrontend::isTplPath).isEmpty()
            || usesRoleDirectories) {
            return;
        }
        Path root = ctx.getGeneratedSourcesRoot();
        Map<String, Path> sources = new TreeMap<>();
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java")).toList()) {
                Path relative = root.relativize(file);
                String className = relative.subpath(1, relative.getNameCount()).toString()
                    .replace(java.io.File.separatorChar, '.').replaceFirst("\\.java$", "");
                Path previous = sources.putIfAbsent(className, file);
                if (previous != null && Files.mismatch(previous, file) != -1) {
                    throw new IOException("Conflicting generated source for monolith class " + className);
                }
            }
        }
        var filer = ctx.getProcessingEnv().getFiler();
        for (var entry : sources.entrySet()) {
            try (var writer = filer.createSourceFile(entry.getKey()).openWriter()) {
                writer.write(Files.readString(entry.getValue()));
            }
        }
    }

    private void generateAwsDurableInputDecoder(
        PipelineCompilationContext ctx,
        OrchestratorBinding binding,
        AwsDurableInputDecoderRenderer renderer,
        RoleMetadataGenerator roleMetadataGenerator,
        ClassName cacheKeyGenerator,
        DescriptorProtos.FileDescriptorSet descriptorSet
    ) {
        if (ctx.getCoordinationHost() != CoordinationHost.AWS_DURABLE) {
            return;
        }
        if (!ctx.isPlatformModeFunction()) {
            throw new IllegalStateException(
                "pipeline.coordination.host=AWS_DURABLE requires pipeline.platform=FUNCTION");
        }
        try {
            DeploymentRole role = DeploymentRole.PIPELINE_SERVER;
            org.pipelineframework.config.template.PipelineTemplateConfig templateConfig =
                ctx.getPipelineTemplateConfig();
            boolean v3GeneratedDomainTypes = templateConfig != null
                && templateConfig.dialect() == org.pipelineframework.config.template.PipelineTemplateDialect.V3;
            renderer.render(binding, Jsr269GenerationContext.create(
                ctx.getProcessingEnv(), resolveRoleOutputDir(ctx, role), role, Set.of(),
                cacheKeyGenerator, descriptorSet, org.pipelineframework.processor.ir.PipelineTransport.REST,
                binding.basePackage(), null, v3GeneratedDomainTypes,
                v3GeneratedDomainTypes ? java.util.Optional.of(templateConfig.typeModel()) : java.util.Optional.empty()));
            roleMetadataGenerator.recordClassWithRole(renderer.decoderFqcn(binding.basePackage()), role.name());
        } catch (IOException failure) {
            throw new IllegalStateException("Failed to generate AWS Durable input decoder", failure);
        }
    }

    private void generateCheckpointBoundaryArtifacts(
        PipelineCompilationContext ctx,
        CheckpointPublicationDescriptorRenderer checkpointPublicationDescriptorRenderer,
        CheckpointSubscriptionHandlerRenderer checkpointSubscriptionHandlerRenderer,
        RoleMetadataGenerator roleMetadataGenerator,
        ClassName cacheKeyGenerator,
        DescriptorProtos.FileDescriptorSet descriptorSet
    ) {
        var pipelineTemplate = ctx.getPipelineTemplateConfig();
        if (pipelineTemplate == null) {
            return;
        }
        generateInboundEventHandler(ctx, pipelineTemplate, roleMetadataGenerator, cacheKeyGenerator, descriptorSet);
        Object orchestratorBindingObj = ctx.getRendererBindings().get(ORCHESTRATOR_BINDING_KEY);
        if (!(orchestratorBindingObj instanceof OrchestratorBinding orchestratorBinding)) {
            return;
        }
        if (pipelineTemplate.output() != null && pipelineTemplate.output().checkpoint() != null) {
            GenerationContext publicationContext = org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                ctx.getProcessingEnv(),
                generationPathResolver.resolveRoleOutputDir(ctx, DeploymentRole.PIPELINE_SERVER),
                DeploymentRole.PIPELINE_SERVER,
                Set.of(),
                cacheKeyGenerator,
                descriptorSet);
            try {
                TypeName publicationPayloadType = ctx.getStepModels().isEmpty()
                    ? null
                    : ctx.getStepModels().getLast().pipelineOutputType();
                ClassName generatedClass = checkpointPublicationDescriptorRenderer.render(
                    pipelineTemplate.basePackage(),
                    pipelineTemplate.output().checkpoint(),
                    publicationPayloadType,
                    publicationContext);
                roleMetadataGenerator.recordClassWithRole(generatedClass, DeploymentRole.PIPELINE_SERVER.name());
            } catch (IOException | RuntimeException e) {
                String message = "Failed to generate checkpoint publication descriptor in base package '"
                    + pipelineTemplate.basePackage()
                    + "': "
                    + e.getMessage();
                ctx.getCompilerDiagnostics().error(message);
                throw new RuntimeException(message, e);
            }
        }
        if (pipelineTemplate.input() != null && pipelineTemplate.input().subscription() != null) {
            GenerationContext handlerContext = org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                ctx.getProcessingEnv(),
                generationPathResolver.resolveRoleOutputDir(ctx, DeploymentRole.PIPELINE_SERVER),
                DeploymentRole.PIPELINE_SERVER,
                Set.of(),
                cacheKeyGenerator,
                descriptorSet);
            try {
                ClassName generatedClass = checkpointSubscriptionHandlerRenderer.render(
                    orchestratorBinding,
                    pipelineTemplate.input().subscription(),
                    handlerContext);
                roleMetadataGenerator.recordClassWithRole(generatedClass, DeploymentRole.PIPELINE_SERVER.name());
            } catch (IOException | RuntimeException e) {
                String message = "Failed to generate checkpoint subscription artifacts in base package '"
                    + pipelineTemplate.basePackage()
                    + "': "
                    + e.getMessage();
                ctx.getCompilerDiagnostics().error(message);
                throw new RuntimeException(message, e);
            }
        }
    }

    private void generateInboundEventHandler(
        PipelineCompilationContext ctx,
        org.pipelineframework.config.template.PipelineTemplateConfig pipelineTemplate,
        RoleMetadataGenerator roleMetadataGenerator,
        ClassName cacheKeyGenerator,
        DescriptorProtos.FileDescriptorSet descriptorSet
    ) {
        if (pipelineTemplate.input() == null || pipelineTemplate.input().event() == null) {
            return;
        }
        var eventConfig = pipelineTemplate.input().event();
        var effectiveConfig = ctx.getEffectivePipelineConfig();
        var connectorBinding = effectiveConfig == null
            ? null
            : effectiveConfig.connectors().get(eventConfig.using());
        if (connectorBinding == null) {
            String message = "input.event.using '" + eventConfig.using()
                + "' does not match any declared connector binding in connectors:";
            ctx.getCompilerDiagnostics().error(message);
            throw new IllegalStateException(message);
        }
        var manifestCatalog = org.pipelineframework.connector.ConnectorProviderManifestLoader.load(
            org.pipelineframework.connector.ConnectorProviderManifestLoader.metadataClassLoader(
                PipelineGenerationPhase.class));
        var providerId = org.pipelineframework.connector.ConnectorProviderId.of(connectorBinding.provider());
        if (manifestCatalog.providers().stream().anyMatch(p -> p.provider().id().equals(providerId))) {
            var descriptor = manifestCatalog.requireInboundEvent(
                providerId, connectorBinding.version(), eventConfig.event(), eventConfig.eventVersion());
            if (!descriptor.typeContract().inputType().equals(eventConfig.type())) {
                String message = "input.event.type '" + eventConfig.type()
                    + "' does not match manifest inbound event type '" + descriptor.typeContract().inputType() + "'";
                ctx.getCompilerDiagnostics().error(message);
                throw new IllegalStateException(message);
            }
        }
        GenerationContext handlerContext = org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
            ctx.getProcessingEnv(),
            generationPathResolver.resolveRoleOutputDir(ctx, DeploymentRole.PIPELINE_SERVER),
            DeploymentRole.PIPELINE_SERVER,
            Set.of(),
            cacheKeyGenerator,
            descriptorSet);
        try {
            TypeName entryInputType = new org.pipelineframework.processor.routing.V3JavaTypeResolver(pipelineTemplate)
                .resolve(eventConfig.type())
                .<TypeName>map(resolved -> resolved)
                .orElseGet(() -> ClassName.get(pipelineTemplate.basePackage() + ".domain", eventConfig.type()));
            ClassName generatedClass = new org.pipelineframework.processor.renderer.InboundEventHandlerRenderer().render(
                pipelineTemplate.basePackage(), eventConfig, connectorBinding, entryInputType, handlerContext);
            roleMetadataGenerator.recordClassWithRole(generatedClass, DeploymentRole.PIPELINE_SERVER.name());
        } catch (IOException | RuntimeException e) {
            String message = "Failed to generate inbound event handler in base package '"
                + pipelineTemplate.basePackage()
                + "': "
                + e.getMessage();
            ctx.getCompilerDiagnostics().error(message);
            throw new RuntimeException(message, e);
        }
    }

    /**
     * Produces the Java outer class name for a protobuf file descriptor.
     *
     * If the file descriptor specifies `java_outer_classname`, that value is returned.
     * Otherwise the protobuf filename (with a trailing `.proto` removed) is converted
     * into a PascalCase identifier by splitting on non-alphanumeric characters and
     * capitalizing each resulting segment.
     *
     * @param fileDescriptor the protobuf file descriptor to derive the outer class name from
     * @return the resolved Java outer class name for the protobuf file
     */
    private String deriveOuterClassName(Descriptors.FileDescriptor fileDescriptor) {
        if (fileDescriptor.getOptions().hasJavaOuterClassname()) {
            return fileDescriptor.getOptions().getJavaOuterClassname();
        }
        String fileName = fileDescriptor.getName();
        int slashIndex = Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\'));
        if (slashIndex >= 0 && slashIndex + 1 < fileName.length()) {
            fileName = fileName.substring(slashIndex + 1);
        }
        if (fileName.endsWith(".proto")) {
            fileName = fileName.substring(0, fileName.length() - 6);
        }
        String[] parts = fileName.split("[^a-zA-Z0-9]+");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (!part.isEmpty()) {
                sb.append(Character.toUpperCase(part.charAt(0)));
                if (part.length() > 1) {
                    sb.append(part.substring(1));
                }
            }
        }
        return sb.toString();
    }

    /**
     * Generate all source and metadata artifacts for a single pipeline step according to its enabled generation targets.
     *
     * This will invoke the appropriate renderers to produce gRPC services, client steps (gRPC, local, REST),
     * REST resources, record generated classes with their deployment roles, and generate side-effect CDI beans
     * when required and permitted by the compilation context.
     *
     * @param ctx the compilation context containing processing environment, aspect models, transport and hosting configuration
     * @param model the pipeline step model to generate artifacts for
     * @param grpcBinding gRPC binding information for rendering gRPC-related artifacts; may be null
     * @param restBinding REST binding information for rendering REST-related artifacts; may be null
     * @param localBinding local-transport binding information for rendering local client artifacts; may be null
     * @param generatedSideEffectBeans a set used to track already-generated side-effect bean keys to avoid duplicates
     * @param descriptorSet protobuf descriptor set used for protobuf-related generation; may be null
     * @param cacheKeyGenerator optional cache key generator class to include in generation contexts; may be null
     * @param roleMetadataGenerator generator used to record generated class names and their deployment roles
     * @param grpcRenderer renderer responsible for producing gRPC service classes
     * @param clientRenderer renderer responsible for producing gRPC client step classes
     * @param localClientRenderer renderer responsible for producing local-transport client step classes
     * @param restClientRenderer renderer responsible for producing REST client step classes
     * @param restRenderer renderer responsible for producing REST resource classes
     * @param restFunctionHandlerRenderer renderer responsible for producing native function handlers for unary REST resources
     * @throws IOException if an I/O error occurs while writing generated sources or renderers perform IO
     */
    private void generateArtifacts(
            PipelineCompilationContext ctx,
            PipelineStepModel model,
            int stepIndex,
            GrpcBinding grpcBinding,
            RestBinding restBinding,
            LocalBinding localBinding,
            Set<String> generatedSideEffectBeans,
            Set<String> enabledAspects,
            DescriptorProtos.FileDescriptorSet descriptorSet,
            ClassName cacheKeyGenerator,
            RoleMetadataGenerator roleMetadataGenerator,
            GrpcServiceAdapterRenderer grpcRenderer,
            PipelineRenderer<GrpcBinding> clientRenderer,
            PipelineRenderer<LocalBinding> localClientRenderer,
            PipelineRenderer<RestBinding> restClientRenderer,
            PipelineRenderer<RestBinding> restRenderer,
            RestFunctionHandlerRenderer restFunctionHandlerRenderer,
            BlockingReactiveBridgeRenderer blockingReactiveBridgeRenderer,
            RemoteOperatorAdapterRenderer remoteOperatorAdapterRenderer,
            DeferredCompletionStepRenderer awaitClientStepRenderer,
            CommandClientStepRenderer commandClientStepRenderer,
            QueryClientStepRenderer queryClientStepRenderer) throws IOException {
        stepArtifactGenerationService.generateArtifactsForModel(
            ctx,
            model,
            stepIndex,
            grpcBinding,
            restBinding,
            localBinding,
            generatedSideEffectBeans,
            enabledAspects,
            descriptorSet,
            cacheKeyGenerator,
            roleMetadataGenerator,
            grpcRenderer,
            clientRenderer,
            localClientRenderer,
            restClientRenderer,
            restRenderer,
            restFunctionHandlerRenderer,
            blockingReactiveBridgeRenderer,
            remoteOperatorAdapterRenderer,
            awaitClientStepRenderer,
            commandClientStepRenderer,
            queryClientStepRenderer);
    }

    /**
     * Collects enabled aspect names from the compilation context and normalizes them to lowercase.
     *
     * @param ctx the pipeline compilation context to read aspect models from
     * @return an unmodifiable set of enabled aspect names in lowercase; empty if no aspects are present
     */
    private Set<String> computeEnabledAspects(PipelineCompilationContext ctx) {
        return Optional.ofNullable(ctx.getAspectModels())
            .orElse(List.of())
            .stream()
            .filter(Objects::nonNull)
            .map(PipelineAspectModel::name)
            .filter(Objects::nonNull)
            .map(aspectName -> aspectName.toLowerCase(Locale.ROOT))
            .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Creates a GenerationContext configured for producing an external adapter for the given deployment role.
     *
     * @param ctx the pipeline compilation context providing the processing environment and generation root
     * @param adapterRole the deployment role that determines the adapter's output directory and target role
     * @param enabledAspects set of enabled aspect names (lowercase); may be empty
     * @param cacheKeyGenerator a ClassName for a cache key generator to include, or {@code null} if none
     * @param descriptorSet optional protobuf FileDescriptorSet to include, or {@code null}
     * @return a GenerationContext configured for external adapter generation for the specified role
     */
    private GenerationContext createExternalAdapterGenerationContext(
            PipelineCompilationContext ctx,
            org.pipelineframework.processor.ir.DeploymentRole adapterRole,
            Set<String> enabledAspects,
            ClassName cacheKeyGenerator,
            DescriptorProtos.FileDescriptorSet descriptorSet) {
        return org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
            ctx.getProcessingEnv(),
            resolveRoleOutputDir(ctx, adapterRole),
            adapterRole,
            enabledAspects,
            cacheKeyGenerator,
            descriptorSet);
    }

    /**
     * Generate orchestrator server and client source artifacts based on the configured orchestrator binding.
     *
     * When the binding transport is REST, emits REST server sources and, if platform-function mode applies and the
     * binding is non-streaming, also emits native function handlers and records their handler classes in role metadata.
     * When the transport is gRPC or unspecified, emits a gRPC server. Server generation is skipped for LOCAL transport.
     * Additionally emits a CLI client when {@code generateCli} is true and emits an ingest client when the transport is
     * neither REST nor LOCAL. Generation I/O failures are reported to the processing environment messager.
     *
     * @param ctx the pipeline compilation context
     * @param descriptorSet protobuf descriptor set used during generation; may be {@code null}
     * @param generateCli whether to generate the CLI orchestrator client
     * @param orchestratorGrpcRenderer renderer for gRPC orchestrator server artifacts
     * @param orchestratorRestRenderer renderer for REST orchestrator server artifacts
     * @param orchestratorFunctionHandlerRenderer renderer for native function orchestrator handlers
     * @param orchestratorCliRenderer renderer for CLI orchestrator client artifacts
     * @param orchestratorIngestClientRenderer renderer for orchestrator ingest client artifacts
     * @param roleMetadataGenerator generator that records generated classes by deployment role
     * @param cacheKeyGenerator optional cache key generator class; may be {@code null}
     */
    private void generateOrchestratorServer(
            PipelineCompilationContext ctx,
            DescriptorProtos.FileDescriptorSet descriptorSet,
            boolean generateCli,
            OrchestratorGrpcRenderer orchestratorGrpcRenderer,
            OrchestratorRestResourceRenderer orchestratorRestRenderer,
            AbstractOrchestratorFunctionHandlerRenderer orchestratorFunctionHandlerRenderer,
            OrchestratorCliRenderer orchestratorCliRenderer,
            OrchestratorIngestClientRenderer orchestratorIngestClientRenderer,
            RoleMetadataGenerator roleMetadataGenerator,
            ClassName cacheKeyGenerator) {
        var pipelineTemplate = ctx.getPipelineTemplateConfig();
        // Get orchestrator binding from context
        Object bindingObj = ctx.getRendererBindings().get("orchestrator");
        if (!(bindingObj instanceof org.pipelineframework.processor.ir.OrchestratorBinding binding)) {
            return;
        }

        org.pipelineframework.config.template.PipelineTemplateConfig template =
            pipelineTemplate;
        boolean v3GeneratedDomainTypes = template != null
            && template.dialect() == org.pipelineframework.config.template.PipelineTemplateDialect.V3;
        java.util.Optional<org.pipelineframework.config.template.PipelineTemplateTypeModel> canonicalTypeModel =
            v3GeneratedDomainTypes ? java.util.Optional.of(template.typeModel()) : java.util.Optional.empty();

        try {
            String transport = binding.normalizedTransport();
            boolean rest = "REST".equalsIgnoreCase(transport);
            boolean local = "LOCAL".equalsIgnoreCase(transport);
            if (rest) {
                org.pipelineframework.processor.ir.DeploymentRole role = org.pipelineframework.processor.ir.DeploymentRole.REST_SERVER;
                orchestratorRestRenderer.render(binding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                    ctx.getProcessingEnv(),
                    resolveRoleOutputDir(ctx, role),
                    role,
                    java.util.Set.of(),
                    cacheKeyGenerator,
                    descriptorSet,
                    ctx.getTransportMode(), binding.basePackage(), null,
                    v3GeneratedDomainTypes, canonicalTypeModel));
                if (ctx.isPlatformModeFunction() && !ctx.isFunctionHttpBridgeEnabled()
                    && !binding.inputStreaming() && !binding.outputStreaming()) {
                    orchestratorFunctionHandlerRenderer.render(binding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        resolveRoleOutputDir(ctx, role),
                        role,
                        java.util.Set.of(),
                        cacheKeyGenerator,
                        descriptorSet,
                        ctx.getTransportMode(), binding.basePackage(), null,
                        v3GeneratedDomainTypes, canonicalTypeModel));
                    roleMetadataGenerator.recordClassWithRole(
                        orchestratorFunctionHandlerRenderer.handlerFqcn(binding.basePackage()),
                        role.name());
                    roleMetadataGenerator.recordClassWithRole(
                        orchestratorFunctionHandlerRenderer.runAsyncHandlerFqcn(binding.basePackage()),
                        role.name());
                    roleMetadataGenerator.recordClassWithRole(
                        orchestratorFunctionHandlerRenderer.statusHandlerFqcn(binding.basePackage()),
                        role.name());
                    roleMetadataGenerator.recordClassWithRole(
                        orchestratorFunctionHandlerRenderer.resultHandlerFqcn(binding.basePackage()),
                        role.name());
                }
            } else if (!local) {
                org.pipelineframework.processor.ir.DeploymentRole role = org.pipelineframework.processor.ir.DeploymentRole.PIPELINE_SERVER;
                orchestratorGrpcRenderer.render(binding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                    ctx.getProcessingEnv(),
                    resolveRoleOutputDir(ctx, role),
                    role,
                    java.util.Set.of(),
                    cacheKeyGenerator,
                    descriptorSet));
            }

            if (generateCli) {
                org.pipelineframework.processor.ir.DeploymentRole role = org.pipelineframework.processor.ir.DeploymentRole.ORCHESTRATOR_CLIENT;
                orchestratorCliRenderer.render(binding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                    ctx.getProcessingEnv(),
                    resolveRoleOutputDir(ctx, role),
                    role,
                    java.util.Set.of(),
                    cacheKeyGenerator,
                    descriptorSet,
                    org.pipelineframework.processor.ir.PipelineTransport.fromStringOptional(binding.normalizedTransport())
                        .orElse(org.pipelineframework.processor.ir.PipelineTransport.GRPC),
                    binding.basePackage(),
                    null,
                    pipelineTemplate != null
                        && pipelineTemplate.dialect() == org.pipelineframework.config.template.PipelineTemplateDialect.V3));
            }

            if (!rest && !local) {
                org.pipelineframework.processor.ir.DeploymentRole role = org.pipelineframework.processor.ir.DeploymentRole.ORCHESTRATOR_CLIENT;
                orchestratorIngestClientRenderer.render(binding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                    ctx.getProcessingEnv(),
                    resolveRoleOutputDir(ctx, role),
                    role,
                    java.util.Set.of(),
                    cacheKeyGenerator,
                    descriptorSet));
            }
        } catch (IOException e) {
            ctx.getCompilerDiagnostics().error(
                "Failed to generate orchestrator server: " + e.getMessage());
        }
    }

    /**
     * Resolves the cache key generator from processing environment options.
     * 
     * @param ctx the compilation context
     * @return the configured cache key generator class name
     */
    private Optional<ClassName> resolveCacheKeyGenerator(PipelineCompilationContext ctx) {
        if (ctx.getProcessingEnv() == null) {
            return Optional.empty();
        }
        String configured = ctx.getCompilerOptions().asMap().get("pipeline.cache.keyGenerator");
        if (configured == null || configured.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(ClassName.bestGuess(configured));
    }

    /**
     * Resolve and ensure existence of the output directory for the given deployment role under the generated sources root.
     *
     * @param ctx  the compilation context used to obtain the generated sources root and the processing environment for reporting
     * @param role the deployment role whose directory name will be derived (role name lowercased with underscores replaced by dashes)
     * @return the role-specific output Path under the generated sources root; if the generated sources root is null returns null; if role is null returns the generated sources root
     */
    private java.nio.file.Path resolveRoleOutputDir(
            PipelineCompilationContext ctx,
            org.pipelineframework.processor.ir.DeploymentRole role) {
        return generationPathResolver.resolveRoleOutputDir(ctx, role);
    }
}
