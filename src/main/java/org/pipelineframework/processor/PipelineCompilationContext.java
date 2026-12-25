package org.pipelineframework.processor;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.annotation.processing.ProcessingEnvironment;

import com.google.protobuf.DescriptorProtos;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import org.pipelineframework.config.PlatformMode;
import org.pipelineframework.processor.ir.GenerationTarget;
import org.pipelineframework.processor.ir.CoordinationHost;
import org.pipelineframework.processor.ir.PipelineAspectModel;
import org.pipelineframework.processor.ir.PipelineOrchestratorModel;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.StepDefinition;
import org.pipelineframework.processor.ir.PipelineTransport;
import org.pipelineframework.processor.mapping.PipelinePlacementModel;
import org.pipelineframework.processor.mapping.PipelineRuntimeMapping;
import org.pipelineframework.processor.mapping.PipelineRuntimeMappingResolution;
import org.pipelineframework.orchestrator.release.PipelinePlacementDescriptor;
import org.pipelineframework.processor.routing.PipelineBranchingPlan;
import org.pipelineframework.processor.representation.ResolvedRepresentationRegistry;
import org.pipelineframework.representation.spi.ResolvedOperationRepresentation;
import org.pipelineframework.processor.composition.ResolvedPipelineDefinitionGraph;
import org.pipelineframework.processor.composition.PipelineReference;
import org.pipelineframework.processor.parser.ParsedPipelineDefinitionCatalog;
import org.pipelineframework.processor.block.ImportedPipelineDefinition;
import org.pipelineframework.config.pipeline.PipelineYamlConfig;

/**
 * Holds the compilation context for the pipeline annotation processing.
 * This class contains all the information needed during the compilation phases.
 */
@Getter
public class PipelineCompilationContext {

    public static final String DEFAULT_RENDERER_PROFILE = "quarkus";

    // Getters
    private final ProcessingEnvironment processingEnv;
    private final Jsr269SourceInventory sourceInventory;
    private final PipelineCompilerOptions compilerOptions;
    private final PipelineCompilerDiagnostics compilerDiagnostics;
    private boolean compilationErrors;
    @Setter
    private Optional<Path> originalPipelineConfig = Optional.empty();
    @Setter
    private Optional<org.pipelineframework.config.source.SourceManifest> sourceManifest = Optional.empty();
    @Setter
    private org.pipelineframework.config.source.SourceSpanIndex sourceSpanIndex =
        org.pipelineframework.config.source.SourceSpanIndex.empty();
    @Setter
    private Optional<Path> classOutputRoot = Optional.empty();
    @Setter
    private boolean allowDeferredReadQueries;
    @Setter
    private boolean deferReadQueriesToFinalRound;
    @Getter(AccessLevel.NONE)
    private Set<String> deferredReadQueryOwners = Set.of();

    /** Returns the enclosing type qualified names whose {@code @ReadQuery} validation was deferred. */
    public Set<String> getDeferredReadQueryOwners() {
        return deferredReadQueryOwners;
    }

    /** Records enclosing type qualified names whose {@code @ReadQuery} validation is deferred to a later round. */
    public void setDeferredReadQueryOwners(Set<String> owners) {
        this.deferredReadQueryOwners = owners == null || owners.isEmpty()
            ? Set.of()
            : java.util.Collections.unmodifiableSet(new java.util.LinkedHashSet<>(owners));
    }

    /** True when the compiler emitted a semantic error, including non-throwing phases. */
    public boolean hasCompilationErrors() { return compilationErrors; }
    @Getter
    @Setter
    private ClassLoader representationProviderClassLoader;

    // Setters
    // Discovered semantic models
    @Setter
    private List<PipelineStepModel> stepModels;
    @Setter
    private List<PipelineAspectModel> aspectModels;
    @Setter
    private List<PipelineAspectModel> aspectsForExpansion; // Non-cache aspects that should be expanded
    @Setter
    private List<PipelineOrchestratorModel> orchestratorModels;
    @Setter
    private org.pipelineframework.config.template.PipelineTemplateConfig pipelineTemplateConfig;
    @Setter
    private List<StepDefinition> stepDefinitions;
    @Setter
    private PipelineBranchingPlan branchingPlan;
    @Setter
    private Map<org.pipelineframework.processor.composition.PipelineReference, PipelineBranchingPlan>
        localDefinitionBranchingPlans;
    @Setter
    @Getter(AccessLevel.NONE)
    private ResolvedPipelineDefinitionGraph resolvedPipelineDefinitionGraph;
    @Setter
    private ParsedPipelineDefinitionCatalog parsedPipelineDefinitionCatalog;
    @Setter
    private List<ImportedPipelineDefinition> importedPipelineDefinitions;
    @Setter
    private PipelineYamlConfig effectivePipelineConfig;
    @Setter
    private Map<String, List<PipelineStepModel>> localDefinitionStepModels;
    @Setter
    private List<String> generatedRootPipelineStepClasses;
    @Setter
    private ResolvedRepresentationRegistry resolvedRepresentationRegistry;
    @Setter
    private org.pipelineframework.processor.representation.RepresentationProviderRegistry representationProviderRegistry;
    @Setter
    private List<ResolvedOperationRepresentation> resolvedOperationRepresentations;
    private final Map<org.pipelineframework.processor.composition.DefinitionLocalLocation,
        org.pipelineframework.processor.representation.ResolvedProviderBoundary> resolvedProviderBoundaries
        = new java.util.LinkedHashMap<>();
    
    private record AwaitDescriptorKey(PipelineReference definition, String stepId) { }

    @Getter(AccessLevel.NONE)
    private final Map<AwaitDescriptorKey, Map<String, Object>> awaitRuntimeDescriptors = new java.util.LinkedHashMap<>();

    @Getter(AccessLevel.NONE)
    private final Map<AwaitDescriptorKey, Set<String>> awaitDescriptorOrigins = new java.util.LinkedHashMap<>();

    /** Retains authored names and kinds before role enrichment and generated-name deduplication. */
    public void recordAwaitDescriptorOrigin(PipelineStepModel model, StepDefinition step) {
        var key = new AwaitDescriptorKey(model.definition(), model.serviceName());
        awaitDescriptorOrigins.computeIfAbsent(key, ignored -> new java.util.LinkedHashSet<>())
            .add("'" + step.name() + "' (" + step.kind() + ")");
    }

    /** Records exactly the descriptor emitted by a renderer in this compilation. */
    public void recordAwaitRuntimeDescriptor(PipelineStepModel model, Map<String, Object> descriptor) {
        if (descriptor.isEmpty()) return;
        var immutable = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(descriptor));
        var key = new AwaitDescriptorKey(model.definition(), model.serviceName());
        var previous = awaitRuntimeDescriptors.putIfAbsent(key, immutable);
        if (previous != null && !previous.equals(immutable)) {
            var origins = awaitDescriptorOrigins.get(key);
            String authoredSteps = origins == null ? "" : " from authored steps " + String.join(" and ", origins);
            throw new IllegalStateException("Conflicting compiled Await descriptors for " + model.definition() + "/"
                + model.serviceName() + authoredSteps);
        }
    }

    public Optional<Map<String, Object>> awaitRuntimeDescriptor(PipelineStepModel model) {
        return Optional.ofNullable(awaitRuntimeDescriptors.get(new AwaitDescriptorKey(model.definition(), model.serviceName())));
    }

    private List<String> physicalRootOrder = List.of();

    public void recordPhysicalRootOrder(List<String> order) {
        physicalRootOrder = List.copyOf(order);
    }

    public List<String> physicalRootOrder() {
        return physicalRootOrder;
    }

    /** The exact child order injected into one generated invocation class. */
    public record GeneratedInvocationOrder(String invocationClass, String definitionId, String callsiteId,
                                           List<String> order) {
        public GeneratedInvocationOrder { order = List.copyOf(order); }
    }

    @Getter(AccessLevel.NONE)
    private final Map<String, GeneratedInvocationOrder> generatedInvocationOrders = new java.util.LinkedHashMap<>();

    public void recordGeneratedInvocationOrder(String invocationClass, String definitionId, String callsiteId,
                                               List<String> order) {
        var value = new GeneratedInvocationOrder(invocationClass, definitionId, callsiteId, order);
        var previous = generatedInvocationOrders.putIfAbsent(invocationClass, value);
        if (previous != null && !previous.equals(value)) {
            throw new IllegalStateException("Conflicting compiled invocation order for " + invocationClass);
        }
    }

    public List<GeneratedInvocationOrder> generatedInvocationOrders() {
        return List.copyOf(generatedInvocationOrders.values());
    }

    // Resolved generation targets
    @Setter
    private Set<GenerationTarget> resolvedTargets;
    
    // Renderer-specific bindings (keyed by transport or target)
    private Map<String, Object> rendererBindings;

    private String rendererProfile;
    
    // Output paths and module information
    private Path generatedSourcesRoot;
    private Path moduleDir;
    private String moduleName;

    private PipelineRuntimeMapping runtimeMapping;
    private PipelineRuntimeMappingResolution runtimeMappingResolution;
    private PipelinePlacementModel placementModel;
    private PipelinePlacementDescriptor placementDescriptor;
    
    // Additional compilation flags and state
    private boolean pluginHost;
    private boolean orchestratorGenerated;
    @Setter
    @Getter(AccessLevel.NONE)
    private boolean functionHttpBridge;
    private PipelineTransport transportMode;
    private PlatformMode platformMode;
    @Setter
    private CoordinationHost coordinationHost;

    private DescriptorProtos.FileDescriptorSet descriptorSet;

    public Optional<ResolvedPipelineDefinitionGraph> getResolvedPipelineDefinitionGraph() {
        return Optional.ofNullable(resolvedPipelineDefinitionGraph);
    }
    
    /**
     * Create a compilation context initialized with source elements captured by its host.
     *
     * The constructed context starts with empty model collections and default modes:
     * transport mode GRPC and platform mode COMPUTE.
     *
     * @param processingEnv the processing environment providing compiler utilities and messaging
     * @param sourceInventory immutable authored source elements discovered by the host
     */
    public PipelineCompilationContext(ProcessingEnvironment processingEnv, Jsr269SourceInventory sourceInventory) {
        this(
            processingEnv,
            sourceInventory,
            new PipelineCompilerOptions(
                processingEnv == null || processingEnv.getOptions() == null ? Map.of() : processingEnv.getOptions()),
            processingEnv == null || processingEnv.getMessager() == null
                ? (severity, message) -> { }
                : new Jsr269PipelineCompilerDiagnostics(processingEnv.getMessager())
        );
    }

    public PipelineCompilationContext(
        ProcessingEnvironment processingEnv,
        Jsr269SourceInventory sourceInventory,
        PipelineCompilerOptions compilerOptions,
        PipelineCompilerDiagnostics compilerDiagnostics
    ) {
        this.processingEnv = processingEnv;
        this.sourceInventory = sourceInventory == null ? Jsr269SourceInventory.empty() : sourceInventory;
        this.compilerOptions = java.util.Objects.requireNonNull(compilerOptions, "compilerOptions must not be null");
        java.util.Objects.requireNonNull(compilerDiagnostics, "compilerDiagnostics must not be null");
        this.compilerDiagnostics = (severity, message) -> {
            if (severity == PipelineCompilerDiagnostics.Severity.ERROR) compilationErrors = true;
            compilerDiagnostics.report(severity, message);
        };
        this.stepModels = List.of();
        this.aspectModels = List.of();
        this.aspectsForExpansion = List.of();
        this.orchestratorModels = List.of();
        this.pipelineTemplateConfig = null;
        this.stepDefinitions = List.of();
        this.branchingPlan = null;
        this.localDefinitionBranchingPlans = Map.of();
        this.parsedPipelineDefinitionCatalog = new ParsedPipelineDefinitionCatalog(List.of(), Map.of());
        this.importedPipelineDefinitions = List.of();
        this.localDefinitionStepModels = Map.of();
        this.generatedRootPipelineStepClasses = List.of();
        this.resolvedRepresentationRegistry = new ResolvedRepresentationRegistry();
        this.resolvedOperationRepresentations = List.of();
        this.resolvedTargets = Set.of();
        this.rendererBindings = Map.of();
        this.placementModel = PipelinePlacementModel.empty();
        this.placementDescriptor = PipelinePlacementDescriptor.empty();
        this.pluginHost = false;
        this.orchestratorGenerated = false;
        this.functionHttpBridge = false;
        this.transportMode = PipelineTransport.GRPC;
        this.rendererProfile = DEFAULT_RENDERER_PROFILE;
        this.transportMode = PipelineTransport.GRPC;
        this.platformMode = PlatformMode.COMPUTE;
        this.coordinationHost = CoordinationHost.NATIVE;
    }

    // Getters for additional properties
    /**
     * Returns the processing environment for this compilation round.
     *
     * @return the processing environment for this compilation round
     */
    public ProcessingEnvironment getProcessingEnv() {
        return processingEnv;
    }

    /**
     * Returns the configured root directory for generated sources.
     *
     * @return the configured root directory for generated sources
     */
    public Path getGeneratedSourcesRoot() {
        return generatedSourcesRoot;
    }

    public void registerResolvedProviderBoundary(
            org.pipelineframework.processor.representation.ResolvedProviderBoundary boundary) {
        var location = new org.pipelineframework.processor.composition.DefinitionLocalLocation(
            boundary.definition(), boundary.boundary().stepName());
        var previous = resolvedProviderBoundaries.putIfAbsent(location, boundary);
        if (previous != null) {
            throw new IllegalStateException("Representation provider boundary already resolved for step '"
                + boundary.boundary().stepName() + "' in definition '" + boundary.definition().logicalId() + "'.");
        }
    }

    public java.util.Optional<org.pipelineframework.processor.representation.ResolvedProviderBoundary>
            getResolvedProviderBoundary(String stepName) {
        return getResolvedProviderBoundary(
            new org.pipelineframework.processor.composition.PipelineReference("$root"), stepName);
    }

    public java.util.Optional<org.pipelineframework.processor.representation.ResolvedProviderBoundary>
            getResolvedProviderBoundary(
                org.pipelineframework.processor.composition.PipelineReference definition,
                String stepName) {
        return java.util.Optional.ofNullable(resolvedProviderBoundaries.get(
            new org.pipelineframework.processor.composition.DefinitionLocalLocation(definition, stepName)));
    }

    public java.util.Collection<org.pipelineframework.processor.representation.ResolvedProviderBoundary>
            getResolvedProviderBoundaries() {
        return java.util.List.copyOf(resolvedProviderBoundaries.values());
    }

    /**
         * Retrieve the resolved module directory for the current compilation.
         *
         * @return the resolved module directory, or `null` if not specified
         */
    public Path getModuleDir() {
        return moduleDir;
    }

    /**
     * Logical module name provided to the annotation processor.
     *
     * @return the module name, or {@code null} if unspecified
     */
    public String getModuleName() {
        return moduleName;
    }

    /**
     * The loaded runtime mapping configuration for the current compilation, if present.
     *
     * @return the loaded PipelineRuntimeMapping, or {@code null} if none is configured
     */
    public org.pipelineframework.processor.mapping.PipelineRuntimeMapping getRuntimeMapping() {
        return runtimeMapping;
    }

    /**
     * Retrieves the resolved pipeline runtime mapping assignments for the current compilation.
     *
     * @return the resolved PipelineRuntimeMappingResolution, or null if no resolution is available
     */
    public org.pipelineframework.processor.mapping.PipelineRuntimeMappingResolution getRuntimeMappingResolution() {
        return runtimeMappingResolution;
    }

    /**
     * Returns whether the module is a plugin host.
     *
     * @return true when the module is a plugin host
     */
    public boolean isPluginHost() {
        return pluginHost;
    }

    /**
     * Returns whether orchestrator artifacts should be generated.
     *
     * @return true when orchestrator artifacts should be generated
     */
    public boolean isOrchestratorGenerated() {
        return orchestratorGenerated;
    }

    /**
     * Indicates whether the current transport mode is gRPC.
     *
     * @return true if the transport mode is GRPC, false otherwise.
     */
    public boolean isTransportModeGrpc() {
        return transportMode == PipelineTransport.GRPC;
    }

    /**
     * Determines if the current transport mode is REST.
     *
     * @return true if the transport mode is REST, false otherwise.
     */
    public boolean isTransportModeRest() {
        return transportMode == PipelineTransport.REST;
    }

    /**
     * Indicates whether the transport mode is Local (in-process).
     *
     * @return `true` if the transport mode is Local, `false` otherwise
     */
    public boolean isTransportModeLocal() {
        return transportMode == PipelineTransport.LOCAL;
    }

    /**
     * Access the configured transport mode for this compilation context.
     *
     * @return the configured PipelineTransport
     */
    public PipelineTransport getTransportMode() {
        return transportMode;
    }

    /**
     * Returns the configured deployment platform mode.
     *
     * @return current platform mode
     */
    public PlatformMode getPlatformMode() {
        return platformMode;
    }

    /**
     * Indicates whether the current platform mode is FUNCTION.
     *
     * @return true when platform mode is FUNCTION
     */
    public boolean isPlatformModeFunction() {
        return platformMode == PlatformMode.FUNCTION;
    }

    /**
     * Indicates whether the current platform mode is COMPUTE.
     *
     * @return true when platform mode is COMPUTE
     */
    public boolean isPlatformModeCompute() {
        return platformMode == PlatformMode.COMPUTE;
    }

    /**
     * Indicates whether generated FUNCTION handlers should be suppressed in favor of an HTTP bridge runtime.
     *
     * @return true when the modular build opts into the HTTP bridge entrypoint
     */
    public boolean isFunctionHttpBridgeEnabled() {
        return functionHttpBridge;
    }

    /**
     * Backward-compatible alias for FUNCTION checks.
     *
     * @return true when platform mode is FUNCTION
     */
    @Deprecated(forRemoval = false)
    public boolean isPlatformModeLambda() {
        return isPlatformModeFunction();
    }

    /**
     * Backward-compatible alias for COMPUTE checks.
     *
     * @return true when platform mode is COMPUTE
     */
    @Deprecated(forRemoval = false)
    public boolean isPlatformModeStandard() {
        return isPlatformModeCompute();
    }

    /**
     * Returns renderer bindings keyed by transport or target.
     *
     * @return renderer bindings keyed by transport or target
     */
    public Map<String, Object> getRendererBindings() {
        return rendererBindings;
    }

    /**
     * Returns the selected renderer profile used during handler rendering.
     *
     * @return renderer profile, defaults to {@link #DEFAULT_RENDERER_PROFILE}
     */
    public String getRendererProfile() {
        return rendererProfile == null || rendererProfile.isBlank() ? DEFAULT_RENDERER_PROFILE : rendererProfile;
    }

    /**
     * Returns the loaded protobuf descriptor set, if available.
     *
     * @return the loaded protobuf descriptor set, if available
     */
    public DescriptorProtos.FileDescriptorSet getDescriptorSet() {
        return descriptorSet;
    }

    // Setters for additional properties
    /**
     * Sets the root directory for generated sources.
     *
     * @param generatedSourcesRoot the root directory for generated sources
     */
    public void setGeneratedSourcesRoot(Path generatedSourcesRoot) {
        this.generatedSourcesRoot = generatedSourcesRoot;
    }

    /**
         * Set the resolved module directory for the current compilation.
         *
         * @param moduleDir the resolved module directory path for this compilation
         */
    public void setModuleDir(Path moduleDir) {
        this.moduleDir = moduleDir;
    }

    /**
         * Set the logical module name used for this compilation.
         *
         * @param moduleName the logical module name for the compilation, or `null` to unset it
         */
    public void setModuleName(String moduleName) {
        this.moduleName = moduleName;
    }

    /**
     * Sets the runtime mapping configuration for the current compilation.
     *
     * @param runtimeMapping runtime mapping configuration
     */
    public void setRuntimeMapping(org.pipelineframework.processor.mapping.PipelineRuntimeMapping runtimeMapping) {
        this.runtimeMapping = runtimeMapping;
    }

    /**
     * Set the resolved runtime mapping assignments used during this compilation.
     *
     * @param runtimeMappingResolution the resolved PipelineRuntimeMappingResolution to apply to this context
     */
    public void setRuntimeMappingResolution(
        org.pipelineframework.processor.mapping.PipelineRuntimeMappingResolution runtimeMappingResolution) {
        this.runtimeMappingResolution = runtimeMappingResolution;
    }

    public PipelinePlacementModel getPlacementModel() {
        return placementModel == null ? PipelinePlacementModel.empty() : placementModel;
    }

    public void setPlacementModel(PipelinePlacementModel placementModel) {
        this.placementModel = placementModel == null ? PipelinePlacementModel.empty() : placementModel;
    }

    public PipelinePlacementDescriptor getPlacementDescriptor() {
        return placementDescriptor == null ? PipelinePlacementDescriptor.empty() : placementDescriptor;
    }

    public void setPlacementDescriptor(PipelinePlacementDescriptor placementDescriptor) {
        this.placementDescriptor = placementDescriptor == null ? PipelinePlacementDescriptor.empty() : placementDescriptor;
    }

    /**
     * Sets whether the module is a plugin host.
     *
     * @param pluginHost whether the module is a plugin host
     */
    public void setPluginHost(boolean pluginHost) {
        this.pluginHost = pluginHost;
    }

    /**
     * Enable or disable generation of orchestrator artifacts for this compilation context.
     *
     * @param orchestratorGenerated true to generate orchestrator artifacts, false to skip generation
     */
    public void setOrchestratorGenerated(boolean orchestratorGenerated) {
        this.orchestratorGenerated = orchestratorGenerated;
    }

    /**
     * Set the transport mode for the compilation context.
     *
     * @param transportMode the transport mode to assign; if `null`, defaults to {@link PipelineTransport#GRPC}
     */
    public void setTransportMode(PipelineTransport transportMode) {
        this.transportMode = transportMode == null ? PipelineTransport.GRPC : transportMode;
    }

    /**
     * Sets the deployment platform mode, defaulting to COMPUTE when null.
     *
     * @param platformMode platform mode
     */
    public void setPlatformMode(PlatformMode platformMode) {
        this.platformMode = platformMode == null ? PlatformMode.COMPUTE : platformMode;
    }

    /**
     * Sets renderer bindings keyed by transport or target.
     *
     * @param rendererBindings renderer bindings keyed by transport or target
     */
    public void setRendererBindings(Map<String, Object> rendererBindings) {
        this.rendererBindings = rendererBindings;
    }

    /**
     * Sets the renderer profile used for selecting deployment-specific renderers.
     *
     * @param rendererProfile renderer profile (for example, {@code quarkus});
     *                        blank values are treated as the default
     */
    public void setRendererProfile(String rendererProfile) {
        this.rendererProfile = (rendererProfile == null || rendererProfile.isBlank())
            ? DEFAULT_RENDERER_PROFILE
            : rendererProfile;
    }

    /**
     * Sets the protobuf descriptor set used for binding resolution.
     *
     * @param descriptorSet the protobuf descriptor set to use for binding resolution
     */
    public void setDescriptorSet(DescriptorProtos.FileDescriptorSet descriptorSet) {
        this.descriptorSet = descriptorSet;
    }
}
