package org.pipelineframework.processor.phase;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.google.protobuf.DescriptorProtos;
import com.squareup.javapoet.ClassName;
import org.pipelineframework.config.template.PipelineTemplateConfig;
import org.pipelineframework.config.template.PipelineTemplateDialect;
import org.pipelineframework.config.template.PipelineTemplateTypeModel;
import org.pipelineframework.generated.GeneratedTypeNames;
import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.ir.DeploymentRole;
import org.pipelineframework.processor.ir.GenerationTarget;
import org.pipelineframework.processor.ir.GrpcBinding;
import org.pipelineframework.processor.ir.LocalBinding;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.PipelineTransport;
import org.pipelineframework.processor.ir.RestBinding;
import org.pipelineframework.processor.renderer.BlockingReactiveBridgeRenderer;
import org.pipelineframework.processor.renderer.GrpcServiceAdapterRenderer;
import org.pipelineframework.processor.renderer.PipelineRenderer;
import org.pipelineframework.processor.renderer.RemoteOperatorAdapterRenderer;
import org.pipelineframework.processor.renderer.AbstractFunctionHandlerRenderer;
import org.pipelineframework.processor.renderer.DeferredCompletionStepRenderer;
import org.pipelineframework.processor.renderer.CommandClientStepRenderer;
import org.pipelineframework.processor.renderer.QueryClientStepRenderer;
import org.pipelineframework.processor.renderer.Jsr269GenerationContext;
import org.pipelineframework.processor.util.ClientStepClassNames;
import org.pipelineframework.processor.util.ResourceNameUtils;
import org.pipelineframework.processor.util.RoleMetadataGenerator;

/**
 * Generates per-step artifacts for enabled generation targets.
 */
class StepArtifactGenerationService {
    private static final String PIPELINE_DOT = NamingPolicy.PIPELINE_PACKAGE_SUFFIX + ".";

    private final GenerationPathResolver pathResolver;
    private final GenerationPolicy generationPolicy;
    private final SideEffectBeanService sideEffectBeanService;

    StepArtifactGenerationService(
            GenerationPathResolver pathResolver,
            GenerationPolicy generationPolicy,
            SideEffectBeanService sideEffectBeanService) {
        this.pathResolver = Objects.requireNonNull(pathResolver, "pathResolver");
        this.generationPolicy = Objects.requireNonNull(generationPolicy, "generationPolicy");
        this.sideEffectBeanService = Objects.requireNonNull(sideEffectBeanService, "sideEffectBeanService");
    }

    /**
     * Generate Java artifacts for a PipelineStepModel across its enabled GenerationTargets.
     *
     * For each enabled target this method renders the appropriate artifact (gRPC service, client steps,
     * local client step, REST resource and function handler, REST client step, remote operator adapter),
     * may generate side-effect beans when required, and records produced class-to-role metadata.
     *
     * @param ctx the pipeline compilation context providing environment and mode flags
     * @param model the pipeline step model describing the service to generate artifacts for
     * @param grpcBinding the gRPC binding for the step, or null if not available
     * @param restBinding the REST binding for the step, or null if not available
     * @param localBinding the local binding for the step, or null if not available
     * @param generatedSideEffectBeans set used to deduplicate side-effect bean generation across steps
     * @param enabledAspects aspects that should be enabled for artifact generation
     * @param descriptorSet protocol buffer descriptor set passed to renderers, may be null
     * @param cacheKeyGenerator class used to generate cache keys for generation artifacts
     * @param roleMetadataGenerator recorder for associating generated class FQCNs with deployment roles
     * @param grpcRenderer renderer used to produce gRPC service artifacts
     * @param clientRenderer renderer used to produce gRPC client-step artifacts
     * @param localClientRenderer renderer used to produce local client-step artifacts
     * @param restClientRenderer renderer used to produce REST client-step artifacts
     * @param restRenderer renderer used to produce REST resource artifacts
     * @param restFunctionHandlerRenderer renderer used to produce REST function handlers when in function mode
     * @param blockingReactiveBridgeRenderer renderer used to produce reactive bridge artifacts for blocking-authored services
     * @param remoteOperatorAdapterRenderer renderer used to produce remote operator adapter artifacts
     * @throws IOException if any renderer or file output operation fails
     */
    void generateArtifactsForModel(
            PipelineCompilationContext ctx,
            PipelineStepModel model,
            Integer stepIndex,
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
            AbstractFunctionHandlerRenderer restFunctionHandlerRenderer,
            BlockingReactiveBridgeRenderer blockingReactiveBridgeRenderer,
            RemoteOperatorAdapterRenderer remoteOperatorAdapterRenderer,
            DeferredCompletionStepRenderer awaitClientStepRenderer,
            CommandClientStepRenderer commandClientStepRenderer,
            QueryClientStepRenderer queryClientStepRenderer) throws IOException {
        PipelineTemplateConfig template = ctx.getPipelineTemplateConfig();
        boolean v3GeneratedDomainTypes = template != null && template.dialect() == PipelineTemplateDialect.V3;
        Optional<PipelineTemplateTypeModel> canonicalTypeModel = v3GeneratedDomainTypes
            ? Optional.of(template.typeModel()) : Optional.empty();
        org.pipelineframework.processor.ir.PipelineTransport stepTransport =
            ctx.getPlacementModel().isStepLocalInSegment(model)
                ? org.pipelineframework.processor.ir.PipelineTransport.LOCAL
                : ctx.getTransportMode();
        boolean localInSegment = ctx.isTransportModeLocal()
            || stepTransport == org.pipelineframework.processor.ir.PipelineTransport.LOCAL;
        for (GenerationTarget target : model.enabledTargets()) {
            switch (target) {
                case COMMAND_CLIENT_STEP -> {
                    String baseName = ResourceNameUtils.normalizeBaseName(model.generatedName());
                    String commandClientClassName = model.servicePackage() + PIPELINE_DOT + baseName + "CommandClientStep";
                    DeploymentRole clientRole = resolveClientRole(model.deploymentRole());
                    var descriptorMetadata = commandClientStepRenderer.renderWithDescriptorMetadata(model, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, clientRole),
                        clientRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet,
                        stepTransport,
                        template == null ? null : template.basePackage(),
                        null,
                        v3GeneratedDomainTypes, canonicalTypeModel));
                    ctx.recordAwaitRuntimeDescriptor(model, descriptorMetadata);
                    roleMetadataGenerator.recordClassWithRole(commandClientClassName, clientRole.name());
                }
                case DEFERRED_COMPLETION_STEP -> {
                    String baseName = ResourceNameUtils.normalizeBaseName(model.generatedName());
                    String awaitClientClassName = model.servicePackage() + PIPELINE_DOT + baseName + "DeferredCompletionStep";
                    DeploymentRole clientRole = resolveClientRole(model.deploymentRole());
                    var descriptorMetadata = awaitClientStepRenderer.renderWithDescriptorMetadata(model, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, clientRole),
                        clientRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet,
                        stepTransport,
                        template == null ? null : template.basePackage(),
                        null,
                        v3GeneratedDomainTypes, canonicalTypeModel), grpcBinding);
                    ctx.recordAwaitRuntimeDescriptor(model, descriptorMetadata);
                    roleMetadataGenerator.recordClassWithRole(awaitClientClassName, clientRole.name());
                }
                case QUERY_CLIENT_STEP -> {
                    String baseName = ResourceNameUtils.normalizeBaseName(model.generatedName());
                    String queryClientClassName = model.servicePackage() + PIPELINE_DOT + baseName + "QueryClientStep";
                    DeploymentRole clientRole = resolveClientRole(model.deploymentRole());
                    queryClientStepRenderer.render(model, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, clientRole),
                        clientRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet,
                        stepTransport,
                        template == null ? null : template.basePackage(),
                        stepIndex,
                        v3GeneratedDomainTypes,
                        canonicalTypeModel));
                    roleMetadataGenerator.recordClassWithRole(queryClientClassName, clientRole.name());
                }
                case DYNAMIC_OPERATION_CLIENT_STEP -> {
                    String baseName = ResourceNameUtils.normalizeBaseName(model.generatedName());
                    String dynamicOperationClientClassName = model.servicePackage() + PIPELINE_DOT
                        + baseName + "DynamicOperationClientStep";
                    DeploymentRole clientRole = resolveClientRole(model.deploymentRole());
                    queryClientStepRenderer.renderDynamicOperation(model, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, clientRole),
                        clientRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet,
                        stepTransport,
                        template == null ? null : template.basePackage(),
                        null,
                        v3GeneratedDomainTypes, canonicalTypeModel));
                    roleMetadataGenerator.recordClassWithRole(dynamicOperationClientClassName, clientRole.name());
                }
                case EXPRESSION_STEP -> {
                    DeploymentRole clientRole = resolveClientRole(model.deploymentRole());
                    var expressionRenderer = new org.pipelineframework.processor.renderer.PureExpressionStepRenderer();
                    expressionRenderer.render(model, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, clientRole),
                        clientRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet,
                        stepTransport,
                        template == null ? null : template.basePackage(),
                        stepIndex,
                        v3GeneratedDomainTypes,
                        canonicalTypeModel));
                    roleMetadataGenerator.recordClassWithRole(
                        org.pipelineframework.processor.renderer.PureExpressionStepRenderer.classNameFor(model).canonicalName(),
                        clientRole.name());
                }
                case PARALLEL_JOIN_STEP -> {
                    DeploymentRole clientRole = resolveClientRole(model.deploymentRole());
                    if (!model.parallelQueries().isEmpty()) {
                        var armContext = Jsr269GenerationContext.create(
                            ctx.getProcessingEnv(),
                            pathResolver.resolveRoleOutputDir(ctx, clientRole),
                            clientRole,
                            enabledAspects,
                            cacheKeyGenerator,
                            descriptorSet,
                            PipelineTransport.LOCAL,
                            template.basePackage(),
                            null,
                            v3GeneratedDomainTypes,
                            canonicalTypeModel);
                        for (var stage : model.parallelQueries()) {
                            PipelineStepModel query = stage.query();
                            queryClientStepRenderer.render(query, armContext);
                            roleMetadataGenerator.recordClassWithRole(
                                ClientStepClassNames.className(query, PipelineTransport.LOCAL), clientRole.name());
                        }
                    }
                    var parallelRenderer = new org.pipelineframework.processor.renderer.ParallelJoinStepRenderer();
                    parallelRenderer.render(model, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, clientRole),
                        clientRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet,
                        stepTransport,
                        template == null ? null : template.basePackage(),
                        stepIndex,
                        v3GeneratedDomainTypes,
                        canonicalTypeModel));
                    roleMetadataGenerator.recordClassWithRole(
                        org.pipelineframework.processor.renderer.ParallelJoinStepRenderer.classNameFor(model).canonicalName(),
                        clientRole.name());
                }
                case GRPC_SERVICE -> {
                    if (model.deploymentRole() == DeploymentRole.PLUGIN_SERVER
                        && !generationPolicy.allowPluginServerArtifacts(ctx)) {
                        break;
                    }
                    if (model.sideEffect() && model.deploymentRole() == DeploymentRole.PLUGIN_SERVER) {
                        DeploymentRole sideEffectOutputRole = ctx.isTransportModeLocal()
                            ? DeploymentRole.ORCHESTRATOR_CLIENT
                            : DeploymentRole.PLUGIN_SERVER;
                        if (ctx.isTransportModeLocal()) {
                            String sideEffectBeanKey = sideEffectBeanKey(model, sideEffectOutputRole);
                            if (generatedSideEffectBeans.add(sideEffectBeanKey)) {
                                sideEffectBeanService.generateSideEffectBean(
                                    ctx,
                                    model,
                                    DeploymentRole.PLUGIN_SERVER,
                                    sideEffectOutputRole,
                                    grpcBinding);
                            }
                        } else {
                            sideEffectBeanService.generateSideEffectBean(
                                ctx,
                                model,
                                DeploymentRole.PLUGIN_SERVER,
                                sideEffectOutputRole,
                                grpcBinding);
                        }
                    }
                    if (ctx.isTransportModeLocal()) {
                        break;
                    }
                    if (grpcBinding == null) {
                        ctx.getCompilerDiagnostics().warning(
                            "Skipping gRPC service generation for '" + model.generatedName()
                                + "' because no gRPC binding is available.");
                        break;
                    }
                    String grpcClassName = model.servicePackage() + PIPELINE_DOT + model.generatedName() + "GrpcService";
                    DeploymentRole grpcRole = model.deploymentRole();
                    grpcRenderer.render(grpcBinding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, grpcRole),
                        grpcRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet,
                        ctx.getTransportMode(),
                        template == null ? null : template.basePackage(),
                        null,
                        v3GeneratedDomainTypes, canonicalTypeModel));
                    roleMetadataGenerator.recordClassWithRole(grpcClassName, grpcRole.name());
                }
                case GRPC_SERVICE_SIDE_EFFECT_ONLY -> {
                    if (!model.sideEffect()) {
                        break;
                    }
                    DeploymentRole sideEffectRole = DeploymentRole.ORCHESTRATOR_CLIENT;
                    String sideEffectBeanKey = sideEffectBeanKey(model, sideEffectRole);
                    if (generatedSideEffectBeans.add(sideEffectBeanKey)) {
                        sideEffectBeanService.generateSideEffectBean(
                            ctx,
                            model,
                            sideEffectRole,
                            sideEffectRole,
                            grpcBinding);
                    }
                    String syntheticFqcn = model.servicePackage() + PIPELINE_DOT + model.serviceName();
                    roleMetadataGenerator.recordClassWithRole(
                        syntheticFqcn,
                        sideEffectRole.name());
                }
                case CLIENT_STEP -> {
                    if (model.deploymentRole() == DeploymentRole.PLUGIN_SERVER && ctx.isPluginHost()) {
                        break;
                    }
                    if (grpcBinding == null) {
                        ctx.getCompilerDiagnostics().warning(
                            "Skipping gRPC client step generation for '" + model.generatedName()
                                + "' because no gRPC binding is available.");
                        break;
                    }
                    String clientClassName = model.servicePackage() + PIPELINE_DOT
                        + ResourceNameUtils.normalizeBaseName(model.generatedName()) + "GrpcClientStep";
                    DeploymentRole clientRole = resolveClientRole(model.deploymentRole());
                    clientRenderer.render(grpcBinding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, clientRole),
                        clientRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet,
                        ctx.getTransportMode(),
                        template == null ? null : template.basePackage(),
                        stepIndex,
                        v3GeneratedDomainTypes, canonicalTypeModel));
                    roleMetadataGenerator.recordClassWithRole(clientClassName, clientRole.name());
                }
                case LOCAL_CLIENT_STEP -> {
                    if (model.deploymentRole() == DeploymentRole.PLUGIN_SERVER && ctx.isPluginHost()) {
                        break;
                    }
                    if (ctx.getProcessingEnv() == null) {
                        break;
                    }
                    if (model.sideEffect()) {
                        DeploymentRole sideEffectRole = localInSegment
                            ? DeploymentRole.ORCHESTRATOR_CLIENT
                            : resolveClientRole(model.deploymentRole());
                        if (sideEffectRole == null) {
                            sideEffectRole = DeploymentRole.ORCHESTRATOR_CLIENT;
                        }
                        String sideEffectBeanKey = sideEffectBeanKey(model, sideEffectRole);
                        if (generatedSideEffectBeans.add(sideEffectBeanKey)) {
                            sideEffectBeanService.generateSideEffectBean(
                                ctx,
                                model,
                                sideEffectRole,
                                sideEffectRole,
                                grpcBinding);
                        }
                    }
                    if (localBinding == null) {
                        ctx.getCompilerDiagnostics().warning(
                            "Skipping local client step generation for '" + model.generatedName()
                                + "' because no local binding is available.");
                        break;
                    }
                    String localClientClassName = model.servicePackage() + PIPELINE_DOT
                        + ResourceNameUtils.normalizeBaseName(model.generatedName())
                        + GeneratedTypeNames.LOCAL_CLIENT_STEP_SUFFIX;
                    DeploymentRole localClientRole = localInSegment && model.sideEffect()
                        ? DeploymentRole.ORCHESTRATOR_CLIENT
                        : resolveClientRole(model.deploymentRole());
                    localClientRenderer.render(localBinding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, localClientRole),
                        localClientRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet,
                        stepTransport,
                        template == null ? null : template.basePackage(),
                        stepIndex,
                        v3GeneratedDomainTypes,
                        canonicalTypeModel));
                    roleMetadataGenerator.recordClassWithRole(localClientClassName, localClientRole.name());
                }
                case REST_RESOURCE -> {
                    if (model.deploymentRole() == DeploymentRole.PLUGIN_SERVER
                        && !generationPolicy.allowPluginServerArtifacts(ctx)) {
                        break;
                    }
                    if (model.sideEffect() && model.deploymentRole() == DeploymentRole.PLUGIN_SERVER) {
                        sideEffectBeanService.generateSideEffectBean(
                            ctx,
                            model,
                            DeploymentRole.REST_SERVER,
                            DeploymentRole.REST_SERVER,
                            grpcBinding);
                    }
                    if (restBinding == null) {
                        ctx.getCompilerDiagnostics().warning(
                            "Skipping REST resource generation for '" + model.generatedName()
                                + "' because no REST binding is available.");
                        break;
                    }
                    String restClassName = model.servicePackage() + PIPELINE_DOT
                        + ResourceNameUtils.normalizeBaseName(model.generatedName()) + "Resource";
                    DeploymentRole restRole = DeploymentRole.REST_SERVER;
                    restRenderer.render(restBinding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, restRole),
                        restRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet,
                        ctx.getTransportMode(),
                        template == null ? null : template.basePackage(),
                        stepIndex,
                        v3GeneratedDomainTypes,
                        canonicalTypeModel).withPlatformMode(ctx.getPlatformMode()));
                    roleMetadataGenerator.recordClassWithRole(restClassName, restRole.name());

                    if (ctx.isPlatformModeFunction() && !ctx.isFunctionHttpBridgeEnabled()) {
                        String handlerClassName =
                            restFunctionHandlerRenderer.handlerFqcn(model.servicePackage(), model.generatedName());
                        restFunctionHandlerRenderer.render(restBinding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                            ctx.getProcessingEnv(),
                            pathResolver.resolveRoleOutputDir(ctx, restRole),
                            restRole,
                            enabledAspects,
                            cacheKeyGenerator,
                            descriptorSet,
                            ctx.getTransportMode(),
                            template == null ? null : template.basePackage(),
                            stepIndex,
                            v3GeneratedDomainTypes,
                            canonicalTypeModel));
                        roleMetadataGenerator.recordClassWithRole(handlerClassName, restRole.name());
                    }
                }
                case REST_CLIENT_STEP -> {
                    if (model.deploymentRole() == DeploymentRole.PLUGIN_SERVER && ctx.isPluginHost()) {
                        break;
                    }
                    if (restBinding == null) {
                        ctx.getCompilerDiagnostics().warning(
                            "Skipping REST client step generation for '" + model.generatedName()
                                + "' because no REST binding is available.");
                        break;
                    }
                    String restClientClassName = model.servicePackage() + PIPELINE_DOT
                        + ResourceNameUtils.normalizeBaseName(model.generatedName()) + "RestClientStep";
                    DeploymentRole restClientRole = resolveClientRole(model.deploymentRole());
                    restClientRenderer.render(restBinding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, restClientRole),
                        restClientRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet,
                        ctx.getTransportMode(),
                        template == null ? null : template.basePackage(),
                        stepIndex,
                        v3GeneratedDomainTypes,
                        canonicalTypeModel).withPlatformMode(ctx.getPlatformMode()));
                    roleMetadataGenerator.recordClassWithRole(restClientClassName, restClientRole.name());
                }
                case BLOCKING_REACTIVE_BRIDGE -> {
                    String bridgeClassName = model.servicePackage() + PIPELINE_DOT
                        + model.generatedName() + "BlockingReactiveBridge";
                    DeploymentRole bridgeRole = model.deploymentRole();
                    blockingReactiveBridgeRenderer.render(model, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, bridgeRole),
                        bridgeRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet));
                    roleMetadataGenerator.recordClassWithRole(bridgeClassName, bridgeRole.name());
                }
                case REMOTE_OPERATOR_ADAPTER -> {
                    if (grpcBinding == null) {
                        ctx.getCompilerDiagnostics().warning(
                            "Skipping remote operator adapter generation for '" + model.generatedName()
                                + "' because no gRPC binding is available.");
                        break;
                    }
                    String adapterClassName = model.servicePackage() + PIPELINE_DOT + model.serviceClassName().simpleName();
                    DeploymentRole adapterRole = model.deploymentRole();
                    remoteOperatorAdapterRenderer.render(grpcBinding, org.pipelineframework.processor.renderer.Jsr269GenerationContext.create(
                        ctx.getProcessingEnv(),
                        pathResolver.resolveRoleOutputDir(ctx, adapterRole),
                        adapterRole,
                        enabledAspects,
                        cacheKeyGenerator,
                        descriptorSet));
                    roleMetadataGenerator.recordClassWithRole(adapterClassName, adapterRole.name());
                }
                default -> {
                    ctx.getCompilerDiagnostics().warning(
                        "Skipping unsupported generation target '" + target
                            + "' for step '" + model.generatedName() + "'.");
                }
            }
        }
    }

    void generateArtifactsForModel(
            PipelineCompilationContext ctx,
            PipelineStepModel model,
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
            AbstractFunctionHandlerRenderer restFunctionHandlerRenderer,
            BlockingReactiveBridgeRenderer blockingReactiveBridgeRenderer,
            RemoteOperatorAdapterRenderer remoteOperatorAdapterRenderer) throws IOException {
        generateArtifactsForModel(
            ctx,
            model,
            null,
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
            new DeferredCompletionStepRenderer(),
            new CommandClientStepRenderer(),
            new QueryClientStepRenderer());
    }

    private DeploymentRole resolveClientRole(DeploymentRole serverRole) {
        if (serverRole == null) {
            return DeploymentRole.ORCHESTRATOR_CLIENT;
        }
        DeploymentRole mapped = generationPolicy.resolveClientRole(serverRole);
        return mapped != null ? mapped : DeploymentRole.ORCHESTRATOR_CLIENT;
    }

    private String sideEffectBeanKey(PipelineStepModel model, DeploymentRole outputRole) {
        return outputRole.name() + ":" + model.servicePackage() + PIPELINE_DOT + model.serviceName();
    }
}
