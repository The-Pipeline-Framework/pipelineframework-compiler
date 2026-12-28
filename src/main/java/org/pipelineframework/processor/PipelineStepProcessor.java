package org.pipelineframework.processor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.annotation.processing.SupportedOptions;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;

import org.pipelineframework.annotation.PipelineOrchestrator;
import org.pipelineframework.annotation.PipelinePlugin;
import org.pipelineframework.annotation.PipelineStep;
import org.pipelineframework.annotation.ReadQuery;
import org.pipelineframework.processor.util.RoleMetadataGenerator;

/**
 * Production JSR-269 host for pipeline compilation.
 *
 * <p>The processor owns annotation-processing lifecycle and discovery signals while delegating
 * semantic and generation work to the ordered {@link PipelineCompiler} phase engine.</p>
 */
@SuppressWarnings("unused")
@SupportedAnnotationTypes({
    "*",
    "org.pipelineframework.annotation.PipelineStep",
    "org.pipelineframework.annotation.PipelinePlugin",
    "org.pipelineframework.annotation.PipelineOrchestrator",
    "org.pipelineframework.annotation.ReadQuery"
})
@SupportedOptions({
    "protobuf.descriptor.path",  // Optional: path to directory containing descriptor files
    "protobuf.descriptor.file",  // Optional: path to a specific descriptor file
    "pipeline.generatedSourcesDir", // Optional: base directory for role-specific generated sources
    "pipeline.generatedSourcesRoot", // Optional: legacy alias for generated sources base directory
    "pipeline.config", // Optional: explicit pipeline.yaml path
    "pipeline.cache.keyGenerator", // Optional: fully-qualified CacheKeyGenerator class for @CacheResult
    "pipeline.orchestrator.generate", // Optional: enable orchestrator endpoint generation
    "pipeline.warnUnreferencedSteps", // Optional: suppress warnings for intentionally runtime-mapped step services
    "pipeline.module", // Optional: logical module name for runtime mapping
    "pipeline.moduleDir", // Optional: explicit module directory for runtime mapping/config discovery
    "project.basedir", // Optional: project base directory used for config discovery fallback
    "pipeline.function.httpBridge", // Optional: prefer HTTP bridge over generated direct function handlers
    "pipeline.platform", // Optional: target deployment platform (COMPUTE|FUNCTION; legacy: STANDARD|LAMBDA)
    "pipeline.coordination.host", // Optional: QUEUE_ASYNC coordination host (NATIVE|AWS_DURABLE)
    "pipeline.transport", // Optional: transport mode (GRPC|REST|LOCAL)
    "pipeline.rest.naming.strategy", // Optional: REST naming strategy (LEGACY|RESOURCEFUL)
    "pipeline.mapper.fallback.enabled", // Optional: enables delegated mapper fallback engine
    "pipeline.parallelism", // Optional: parallelism mode (PARALLEL|SEQUENTIAL|AUTO)
    "persistence.backend", // Optional: snapshot persistence backend (sql|mongodb|document|all|none)
    "persistence.provider.class", // Optional: persistence provider class hint
    "tpf.census.enabled",
    "tpf.census.mode",
    "tpf.census.preview",
    "tpf.census.hostSocket",
    "pipeline.codegen.rendererProfile" // Optional: renderer profile selection (quarkus)
})
public class PipelineStepProcessor extends AbstractProcessingTool {

    private final PipelineCompiler compiler;
    private boolean compilationExecuted;
    private final java.util.Set<String> pendingReadQueryOwners = new java.util.LinkedHashSet<>();
    private final java.util.Set<Element> pendingDetachedReadQueries = new java.util.LinkedHashSet<>();
    private java.util.Optional<org.pipelineframework.processor.census.BuildCensusObservation> pendingCensus = java.util.Optional.empty();

    private static final class CensusReporterHolder {
        private static final org.pipelineframework.processor.census.BuildCensusReporter INSTANCE =
            new org.pipelineframework.processor.census.BuildCensusReporter();
    }

    /** Creates the service-loader compatible production processor. */
    public PipelineStepProcessor() {
        this.compiler = PipelineCompiler.production(observation -> pendingCensus = java.util.Optional.of(observation));
    }

    PipelineStepProcessor(PipelineCompiler compiler) {
        this.compiler = Objects.requireNonNull(compiler, "compiler must not be null");
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public synchronized void init(ProcessingEnvironment processingEnv) {
        super.init(processingEnv);
        compilationExecuted = false;
        pendingReadQueryOwners.clear();
        pendingDetachedReadQueries.clear();
        pendingCensus = java.util.Optional.empty();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        if (compilationExecuted) {
            collectReadQueryElements(roundEnv.getElementsAnnotatedWith(ReadQuery.class));
            if (roundEnv.processingOver()) {
                boolean readQueryFailed = !roundEnv.errorRaised() && emitCollectedReadQueries(roundEnv);
                if (!readQueryFailed && !roundEnv.errorRaised()) {
                    try {
                        pendingCensus.ifPresent(candidate ->
                            CensusReporterHolder.INSTANCE.submit(candidate.host(), candidate.summary()));
                    } catch (RuntimeException unavailable) {
                        // Census initialization and handoff cannot alter compiler results.
                    }
                }
                pendingCensus = java.util.Optional.empty();
            }
            return false;
        }

        Set<? extends Element> pipelineStepElements = roundEnv.getElementsAnnotatedWith(PipelineStep.class);
        Set<? extends Element> orchestratorElements = roundEnv.getElementsAnnotatedWith(PipelineOrchestrator.class);
        Set<? extends Element> pluginElements = roundEnv.getElementsAnnotatedWith(PipelinePlugin.class);
        Set<? extends Element> readQueryElements = roundEnv.getElementsAnnotatedWith(ReadQuery.class);
        boolean hasRelevantAnnotations = !pipelineStepElements.isEmpty()
            || !orchestratorElements.isEmpty()
            || !pluginElements.isEmpty()
            || !readQueryElements.isEmpty();

        if (!hasRelevantAnnotations && !hasPipelineConfigSignal()) {
            writeRoleMetadataWhenProcessingCompletes(annotations, roundEnv);
            return false;
        }

        PipelineCompilationContext context = new PipelineCompilationContext(
            processingEnv,
            new Jsr269SourceInventory(
                pipelineStepElements,
                orchestratorElements,
                pluginElements,
                roundEnv.getRootElements(),
                readQueryElements
            ),
            new PipelineCompilerOptions(processingEnv.getOptions()),
            new Jsr269PipelineCompilerDiagnostics(processingEnv.getMessager())
        );
        context.setRepresentationProviderClassLoader(getClass().getClassLoader());
        context.setAllowDeferredReadQueries(!roundEnv.processingOver());
        context.setDeferReadQueriesToFinalRound(!roundEnv.processingOver());
        collectReadQueryElements(readQueryElements);
        try {
            compiler.compile(context);
        } catch (PipelineCompilationException failure) {
            emitFailureDiagnostics(failure);
        }
        if (!context.getDeferredReadQueryOwners().isEmpty()) {
            pendingReadQueryOwners.addAll(context.getDeferredReadQueryOwners());
        }
        if (roundEnv.processingOver()) {
            pendingReadQueryOwners.clear();
            pendingDetachedReadQueries.clear();
        }
        compilationExecuted = true;
        return false;
    }

    private void collectReadQueryElements(Set<? extends Element> elements) {
        for (Element element : elements) {
            if (element.getEnclosingElement() instanceof TypeElement owner) {
                pendingReadQueryOwners.add(owner.getQualifiedName().toString());
            } else {
                pendingDetachedReadQueries.add(element);
            }
        }
    }

    private boolean emitCollectedReadQueries(RoundEnvironment roundEnv) {
        if (pendingReadQueryOwners.isEmpty() && pendingDetachedReadQueries.isEmpty()) {
            return false;
        }
        java.util.Set<Element> reResolved = new java.util.LinkedHashSet<>();
        for (String ownerFqn : pendingReadQueryOwners) {
            TypeElement owner = processingEnv.getElementUtils().getTypeElement(ownerFqn);
            if (owner == null) {
                continue;
            }
            for (Element enclosed : owner.getEnclosedElements()) {
                if (hasReadQueryAnnotation(enclosed)) {
                    reResolved.add(enclosed);
                }
            }
        }
        reResolved.addAll(pendingDetachedReadQueries);
        pendingReadQueryOwners.clear();
        pendingDetachedReadQueries.clear();
        if (reResolved.isEmpty()) {
            return false;
        }

        PipelineCompilationContext finalContext = new PipelineCompilationContext(
            processingEnv,
            new Jsr269SourceInventory(Set.of(), Set.of(), Set.of(), roundEnv.getRootElements(), reResolved),
            new PipelineCompilerOptions(processingEnv.getOptions()),
            new Jsr269PipelineCompilerDiagnostics(processingEnv.getMessager())
        );
        finalContext.setAllowDeferredReadQueries(false);
        try {
            var outcome = new org.pipelineframework.processor.util.ReadQueryDescriptorGenerator(processingEnv)
                .writeReadQueries(finalContext);
            return outcome == org.pipelineframework.processor.util.ReadQueryDescriptorGenerator.Outcome.FAILED;
        } catch (java.io.IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                "Failed to write read-queries descriptor: " + e.getMessage());
            return true;
        }
    }

    private static boolean hasReadQueryAnnotation(Element element) {
        for (javax.lang.model.element.AnnotationMirror mirror : element.getAnnotationMirrors()) {
            Element annotationElement = mirror.getAnnotationType().asElement();
            if (annotationElement instanceof TypeElement te
                && "org.pipelineframework.annotation.ReadQuery".equals(te.getQualifiedName().toString())) {
                return true;
            }
        }
        return false;
    }

    private void writeRoleMetadataWhenProcessingCompletes(
        Set<? extends TypeElement> annotations,
        RoundEnvironment roundEnv
    ) {
        if (!annotations.isEmpty() || !roundEnv.processingOver()) {
            return;
        }
        try {
            new RoleMetadataGenerator(processingEnv).writeRoleMetadata();
        } catch (Exception failure) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                "Failed to write role metadata: " + failure.getMessage());
        }
    }

    private void emitFailureDiagnostics(PipelineCompilationException failure) {
        Throwable phaseFailure = failure.getCause();
        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
            "Pipeline compilation failed in phase '" + failure.phaseName() + "': " + phaseFailure.getMessage());
        Throwable cause = phaseFailure.getCause();
        if (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                "Cause: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    boolean hasPipelineConfigSignal() {
        String configuredPath = processingEnv.getOptions().get("pipeline.config");
        if (configuredPath != null && !configuredPath.isBlank()) {
            Path configured = Path.of(configuredPath.trim());
            if (Files.exists(configured) && Files.isRegularFile(configured) && Files.isReadable(configured)) {
                return true;
            }
            processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                "Ignoring pipeline.config because it is not a readable file: " + configuredPath);
            return false;
        }

        Path basePath = null;
        String moduleDir = processingEnv.getOptions().get("pipeline.moduleDir");
        if (moduleDir != null && !moduleDir.isBlank()) {
            basePath = Path.of(moduleDir);
        } else {
            String generatedSourcesDir = processingEnv.getOptions().get("pipeline.generatedSourcesDir");
            if (generatedSourcesDir == null || generatedSourcesDir.isBlank()) {
                generatedSourcesDir = processingEnv.getOptions().get("pipeline.generatedSourcesRoot");
            }
            if (generatedSourcesDir != null && !generatedSourcesDir.isBlank()) {
                Path candidate = Path.of(generatedSourcesDir);
                for (int i = 0; i < 3 && candidate != null; i++) {
                    candidate = candidate.getParent();
                }
                basePath = candidate;
            }
        }
        if (basePath == null) {
            String baseDir = processingEnv.getOptions().get("project.basedir");
            if (baseDir == null || baseDir.isBlank()) {
                baseDir = System.getProperty("maven.multiModuleProjectDirectory");
            }
            if (baseDir == null || baseDir.isBlank()) {
                return false;
            }
            basePath = Path.of(baseDir);
        }

        if (Files.exists(basePath.resolve("pipeline.tpl")) || Files.exists(basePath.resolve("pipeline.yaml"))) {
            return true;
        }
        return Files.exists(basePath.resolve(Path.of("src", "main", "resources", "pipeline.tpl")))
            || Files.exists(basePath.resolve(Path.of("src", "main", "resources", "pipeline.yaml")));
    }
}
