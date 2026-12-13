/*
 * Copyright (c) 2023-2025 Mariano Barcia
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.pipelineframework.processor.phase;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Function;
import java.util.Map;
import javax.annotation.processing.Messager;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.tools.Diagnostic;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.pipelineframework.config.PlatformMode;
import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.PipelineCompilerDiagnostics;
import org.pipelineframework.processor.mapping.PipelineRuntimeMapping.Layout;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for PipelineDiscoveryPhase */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PipelineDiscoveryPhaseTest {

    @TempDir
    Path tempDir;

    @Mock
    private ProcessingEnvironment processingEnv;

    @Mock
    private RoundEnvironment roundEnv;

    @Mock
    private Messager messager;

    @BeforeEach
    void setUp() {
        when(processingEnv.getMessager()).thenReturn(messager);
        when(processingEnv.getElementUtils())
                .thenReturn(mock(javax.lang.model.util.Elements.class));
        when(processingEnv.getFiler()).thenReturn(mock(javax.annotation.processing.Filer.class));
        when(processingEnv.getSourceVersion()).thenReturn(SourceVersion.RELEASE_21);
    }

    @Test
    void discoversInlineMonolithDefaultsAndHonorsAnExternalOverride() throws Exception {
        Path tpl = Files.writeString(tempDir.resolve("pipeline.tpl"), """
            module com.example
            app "Standalone" via rest on function
            runtime (layout = monolith)
            record Input
              value: string
            record Output
              value: string
            pipeline of Output: main
              transform Input
            """);
        when(processingEnv.getOptions()).thenReturn(Map.of(
            "pipeline.config", tpl.toString(),
            "pipeline.moduleDir", tempDir.toString(),
            "pipeline.module", "standalone",
            "pipeline.orchestrator.generate", ""));

        var inline = new PipelineCompilationContext(processingEnv,
            org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));
        new PipelineDiscoveryPhase().execute(inline);
        assertEquals(Layout.MONOLITH, inline.getRuntimeMapping().layout());
        assertEquals("standalone", inline.getRuntimeMapping().defaults().module());
        assertTrue(inline.isOrchestratorGenerated());

        Files.writeString(tempDir.resolve("pipeline.runtime.yaml"), """
            layout: pipeline-runtime
            runtimes: { worker: {} }
            modules: { worker-module: { runtime: worker } }
            defaults: { runtime: worker, module: worker-module }
            """);
        var overridden = new PipelineCompilationContext(processingEnv,
            org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));
        new PipelineDiscoveryPhase().execute(overridden);
        assertEquals(Layout.PIPELINE_RUNTIME, overridden.getRuntimeMapping().layout());
        assertEquals("worker-module", overridden.getRuntimeMapping().defaults().module());
        assertFalse(overridden.isOrchestratorGenerated());
    }

    @Test
    void discoveryRejectsAuthoredCollisionsBeforeParsingOrLowering() throws Exception {
        Path yaml = tempDir.resolve("pipeline.yaml");
        Files.writeString(yaml, """
            version: 3
            appName: Ambiguous routing
            basePackage: com.example
            transport: LOCAL
            contract: { input: A, output: Result }
            types:
              A: { fields: [[value, string]] }
              B: { fields: [[value, string]] }
              Result: { fields: [[value, string]] }
            steps:
              - { name: First, service: com.example.First, input: A, output: B, cardinality: ONE_TO_ONE }
              - { name: Middle, service: com.example.Middle, input: B, output: A, cardinality: ONE_TO_ONE }
              - { name: Later, service: com.example.Later, input: A, output: Result, cardinality: ONE_TO_ONE }
            """);
        when(processingEnv.getOptions()).thenReturn(Map.of("pipeline.config", yaml.toString()));
        var context = new PipelineCompilationContext(processingEnv,
            org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));
        var failure = assertThrows(IllegalArgumentException.class, () -> new PipelineDiscoveryPhase().execute(context));
        assertTrue(failure.getMessage().contains("'A'"), failure.getMessage());
        assertTrue(failure.getMessage().contains("First"), failure.getMessage());
        assertTrue(failure.getMessage().contains("Later"), failure.getMessage());
    }

    @Test
    void discoveryStoresRecurrentContinuationInTemplateAndParsedCatalogue() throws Exception {
        Path yaml = tempDir.resolve("pipeline.yaml");
        Files.writeString(yaml, """
            version: 3
            appName: Recurrent agent
            basePackage: com.example
            transport: LOCAL
            contract: { input: TurnState, output: Result }
            types:
              TurnState: { fields: [[turn, int32]] }
              Result: { fields: [[message, string]] }
              TurnOutcome: { variants: { again: TurnState, finished: Result } }
            pipelines:
              agent:
                input: TurnState
                output: Result
                steps:
                  - name: Decide next turn
                    service: com.example.Advance
                    cardinality: ONE_TO_ONE
                    input: TurnState
                    output: TurnOutcome
                    java: { input: com.example.domain.TurnState, output: com.example.domain.TurnOutcome }
                  - name: Continue
                    pipeline: self
                    cardinality: ONE_TO_ONE
                    input: TurnOutcome
                    accepts: [TurnState]
                    output: Result
                    java: { input: com.example.domain.TurnState, output: com.example.domain.Result }
            steps:
              - name: Run agent
                pipeline: agent
                cardinality: ONE_TO_ONE
                input: TurnState
                output: Result
                java: { input: com.example.domain.TurnState, output: com.example.domain.Result }
            """);
        when(processingEnv.getOptions()).thenReturn(Map.of("pipeline.config", yaml.toString()));
        var context = new PipelineCompilationContext(processingEnv,
            org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));

        new PipelineDiscoveryPhase().execute(context);

        var template = assertInstanceOf(org.pipelineframework.config.template.PipelineTemplateConfig.class,
            context.getPipelineTemplateConfig());
        assertEquals("Continue", template.pipelines().get("agent").steps().getLast().name());
        assertEquals(java.util.List.of("TurnState"), template.pipelines().get("agent").steps().getLast().accepts());
        assertEquals("Continue", context.getParsedPipelineDefinitionCatalog().localDefinitions().get("agent")
            .getLast().name());
        assertEquals(java.util.List.of("TurnState"), context.getParsedPipelineDefinitionCatalog().localDefinitions()
            .get("agent").getLast().accepts());
    }

    @Test
    void testDiscoveryPhaseInitialization() {
        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        assertNotNull(phase);
        assertEquals("Pipeline Discovery Phase", phase.name());
    }

    @Test
    void testDiscoveryPhaseExecution_defaultValues() throws Exception {
        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));

        phase.execute(context);

        assertNotNull(context.getGeneratedSourcesRoot());
        assertNotNull(context.getModuleDir());
        assertFalse(context.isPluginHost());
        assertTrue(context.isTransportModeGrpc());
        assertEquals(PlatformMode.COMPUTE, context.getPlatformMode());
        assertNotNull(context.getAspectModels());
        assertTrue(context.getAspectModels().isEmpty());
        assertNotNull(context.getOrchestratorModels());
        assertTrue(context.getOrchestratorModels().isEmpty());
    }

    @Test
    void testDiscoveryPhaseExecution_trimsFunctionHttpBridgeOption() throws Exception {
        when(processingEnv.getOptions()).thenReturn(Map.of("pipeline.function.httpBridge", " true "));

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));

        phase.execute(context);

        assertTrue(context.isFunctionHttpBridgeEnabled());
    }

    @Test
    void testDiscoveryPhaseExecution_rejectsInvalidFunctionHttpBridgeOption() {
        when(processingEnv.getOptions()).thenReturn(Map.of("pipeline.function.httpBridge", "enabled"));

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));

        IllegalArgumentException error =
            assertThrows(IllegalArgumentException.class, () -> phase.execute(context));

        assertTrue(error.getMessage().contains("pipeline.function.httpBridge"));
    }

    @Test
    void testDiscoveryPhaseExecution_defaultsRendererProfileToQuarkus() throws Exception {
        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));

        phase.execute(context);

        assertEquals(PipelineCompilationContext.DEFAULT_RENDERER_PROFILE, context.getRendererProfile());
    }

    @Test
    void testDiscoveryPhaseExecution_acceptsRendererProfileOption() throws Exception {
        when(processingEnv.getOptions()).thenReturn(Map.of("pipeline.codegen.rendererProfile", "QUARKUS"));

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));

        phase.execute(context);

        assertEquals("quarkus", context.getRendererProfile());
    }

    @Test
    void testDiscoveryPhaseExecution_rejectsRetiredSpringRendererProfileOption() {
        when(processingEnv.getOptions()).thenReturn(Map.of("pipeline.codegen.rendererProfile", "SPRING"));

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));

        IllegalArgumentException error =
            assertThrows(IllegalArgumentException.class, () -> phase.execute(context));

        assertTrue(error.getMessage().contains("ADR-0094"));
        assertTrue(error.getMessage().contains("pipelineframework-spring-host-starter"));
    }

    @Test
    void testDiscoveryPhaseExecution_rejectsUnknownRendererProfileOption() {
        when(processingEnv.getOptions()).thenReturn(Map.of("pipeline.codegen.rendererProfile", "vertx"));

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));

        IllegalArgumentException error =
            assertThrows(IllegalArgumentException.class, () -> phase.execute(context));

        assertTrue(error.getMessage().contains("pipeline.codegen.rendererProfile"));
        assertTrue(error.getMessage().contains("quarkus"));
    }

    @Test
    void testDiscoveryPhaseExecution_acceptsLegacyRendererProfileOption() throws Exception {
        when(processingEnv.getOptions()).thenReturn(Map.of("pipeline.codegen.renderer-profile", "QUARKUS"));

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));

        phase.execute(context);

        assertEquals("quarkus", context.getRendererProfile());
    }

    @Test
    void testDiscoveryPhaseExecution_nullRoundEnv() throws Exception {
        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventory.empty());

        phase.execute(context);

        assertNotNull(context.getGeneratedSourcesRoot());
        assertFalse(context.isPluginHost());
        assertTrue(context.getOrchestratorModels().isEmpty());
    }

    @Test
    void testDiscoveryPhaseExecution_nullProcessingEnv() throws Exception {
        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(null, org.pipelineframework.processor.Jsr269SourceInventory.empty());

        phase.execute(context);

        assertNotNull(context.getGeneratedSourcesRoot());
        assertNotNull(context.getModuleDir());
        assertFalse(context.isPluginHost());
    }

    @Test
    void testConstructorInjection() {
        DiscoveryPathResolver pathResolver = new DiscoveryPathResolver();
        DiscoveryConfigLoader configLoader = new DiscoveryConfigLoader();
        TransportPlatformResolver tpResolver = new TransportPlatformResolver();

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase(pathResolver, configLoader, tpResolver);
        assertNotNull(phase);
        assertEquals("Pipeline Discovery Phase", phase.name());
    }

    @Test
    void testConstructorInjection_rejectsNull() {
        assertThrows(NullPointerException.class,
            () -> new PipelineDiscoveryPhase(null, new DiscoveryConfigLoader(), new TransportPlatformResolver()));
        assertThrows(NullPointerException.class,
            () -> new PipelineDiscoveryPhase(new DiscoveryPathResolver(), null, new TransportPlatformResolver()));
        assertThrows(NullPointerException.class,
            () -> new PipelineDiscoveryPhase(new DiscoveryPathResolver(), new DiscoveryConfigLoader(), null));
    }

    @Test
    void discoveryReportsYamlStepDefinitionErrorsToMessager() throws Exception {
        Path yaml = tempDir.resolve("pipeline.yaml");
        Files.writeString(yaml, """
            version: 3
            appName: "Test"
            basePackage: "com.example"
            types:
              TestInput:
                fields: [[id, uuid]]
              TestOutput:
                fields: [[id, uuid]]
            steps:
              - name: "bad-step"
                cardinality: ONE_TO_ONE
                input: TestInput
                output: TestOutput
                service: "com.example.InternalService"
                delegate: "com.example.ExternalService"
            """);
        when(processingEnv.getOptions()).thenReturn(Map.of("pipeline.config", yaml.toString()));

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));
        phase.execute(context);

        verify(messager).printMessage(
            eq(Diagnostic.Kind.ERROR),
            contains("Skipping step 'bad-step':"));
        assertNotNull(context.getStepDefinitions());
        assertTrue(context.getStepDefinitions().isEmpty());
    }

    @Test
    void executeResolvesPipelineConfigOnceAndReusesItAcrossLoaders() throws Exception {
        DiscoveryPathResolver pathResolver = mock(DiscoveryPathResolver.class);
        DiscoveryConfigLoader configLoader = mock(DiscoveryConfigLoader.class);
        TransportPlatformResolver tpResolver = mock(TransportPlatformResolver.class);

        Path generatedSourcesRoot = tempDir.resolve("target/generated-sources/pipeline");
        Path moduleDir = tempDir;
        Path pipelineConfig = tempDir.resolve("pipeline.yaml");
        Files.writeString(pipelineConfig, "appName: test");

        when(pathResolver.resolveGeneratedSourcesRoot(Map.of())).thenReturn(generatedSourcesRoot);
        when(pathResolver.resolveModuleDir(Map.of(), generatedSourcesRoot)).thenReturn(moduleDir);
        when(pathResolver.resolveModuleName(Map.of())).thenReturn("test-module");

        when(configLoader.resolvePipelineConfigPath(
            eq(Map.of()), eq(moduleDir), any(PipelineCompilerDiagnostics.class)))
            .thenReturn(java.util.Optional.of(pipelineConfig));
        when(configLoader.loadAspects(eq(pipelineConfig), any(PipelineCompilerDiagnostics.class)))
            .thenReturn(java.util.List.of());
        when(configLoader.loadTemplateConfig(eq(pipelineConfig), any(), any(), any(PipelineCompilerDiagnostics.class)))
            .thenReturn(null);
        when(configLoader.loadStepConfig(
            eq(pipelineConfig),
            any(Function.class),
            any(Function.class),
            any(PipelineCompilerDiagnostics.class)))
            .thenReturn(new org.pipelineframework.processor.config.PipelineStepConfigLoader.StepConfig(
                "com.example", "GRPC", "COMPUTE", java.util.List.of(), java.util.List.of()));
        when(configLoader.loadRuntimeMapping(eq(moduleDir), any(PipelineCompilerDiagnostics.class))).thenReturn(null);
        when(tpResolver.resolveTransport(eq("GRPC"), any(PipelineCompilerDiagnostics.class)))
            .thenReturn(org.pipelineframework.processor.ir.PipelineTransport.GRPC);
        when(tpResolver.resolvePlatform(eq("COMPUTE"), any(PipelineCompilerDiagnostics.class)))
            .thenReturn(org.pipelineframework.config.PlatformMode.COMPUTE);
        when(processingEnv.getOptions()).thenReturn(Map.of());

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase(pathResolver, configLoader, tpResolver);
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));
        when(roundEnv.getElementsAnnotatedWith(org.pipelineframework.annotation.PipelineOrchestrator.class))
            .thenReturn(java.util.Set.of());
        when(roundEnv.getElementsAnnotatedWith(org.pipelineframework.annotation.PipelinePlugin.class))
            .thenReturn(java.util.Set.of());

        phase.execute(context);

        verify(configLoader, times(1))
            .resolvePipelineConfigPath(eq(Map.of()), eq(moduleDir), any(PipelineCompilerDiagnostics.class));
        verify(configLoader, times(1)).loadAspects(eq(pipelineConfig), any(PipelineCompilerDiagnostics.class));
        verify(configLoader, times(1)).loadTemplateConfig(eq(pipelineConfig), any(), any(), any(PipelineCompilerDiagnostics.class));
        verify(configLoader, times(1)).loadStepConfig(
            eq(pipelineConfig),
            any(Function.class),
            any(Function.class),
            any(PipelineCompilerDiagnostics.class));
        verify(configLoader, times(1)).loadRuntimeMapping(eq(moduleDir), any(PipelineCompilerDiagnostics.class));
        assertEquals(generatedSourcesRoot, context.getGeneratedSourcesRoot());
        assertEquals(moduleDir, context.getModuleDir());
        assertEquals("test-module", context.getModuleName());
        assertNotNull(context.getAspectModels());
        assertNotNull(context.getStepDefinitions());
        assertTrue(context.getStepDefinitions().isEmpty());
        assertTrue(context.isTransportModeGrpc());
        assertEquals(PlatformMode.COMPUTE, context.getPlatformMode());
    }

    @Test
    void executePassesProcessorOptionsForTransportResolution() throws Exception {
        DiscoveryPathResolver pathResolver = mock(DiscoveryPathResolver.class);
        DiscoveryConfigLoader configLoader = mock(DiscoveryConfigLoader.class);
        TransportPlatformResolver tpResolver = mock(TransportPlatformResolver.class);

        Path generatedSourcesRoot = tempDir.resolve("target/generated-sources/pipeline");
        Path moduleDir = tempDir;
        Path pipelineConfig = tempDir.resolve("pipeline.yaml");
        Files.writeString(pipelineConfig, "appName: test\ntransport: GRPC");

        Map<String, String> processorOptions = Map.of("pipeline.transport", "LOCAL");
        when(processingEnv.getOptions()).thenReturn(processorOptions);
        when(pathResolver.resolveGeneratedSourcesRoot(processorOptions)).thenReturn(generatedSourcesRoot);
        when(pathResolver.resolveModuleDir(processorOptions, generatedSourcesRoot)).thenReturn(moduleDir);
        when(pathResolver.resolveModuleName(processorOptions)).thenReturn("test-module");

        when(configLoader.resolvePipelineConfigPath(
            eq(processorOptions), eq(moduleDir), any(PipelineCompilerDiagnostics.class)))
            .thenReturn(java.util.Optional.of(pipelineConfig));
        when(configLoader.loadAspects(eq(pipelineConfig), any(PipelineCompilerDiagnostics.class)))
            .thenReturn(java.util.List.of());
        when(configLoader.loadTemplateConfig(eq(pipelineConfig), any(), any(), any(PipelineCompilerDiagnostics.class)))
            .thenReturn(null);
        when(configLoader.loadStepConfig(
            eq(pipelineConfig),
            any(Function.class),
            any(Function.class),
            any(PipelineCompilerDiagnostics.class)))
            .thenAnswer(invocation -> {
                Function<String, String> propertyLookup = invocation.getArgument(1);
                String transportOverride = propertyLookup.apply("pipeline.transport");
                assertEquals("LOCAL", transportOverride, "Processor option should be passed to config loader");
                return new org.pipelineframework.processor.config.PipelineStepConfigLoader.StepConfig(
                    "com.example", "LOCAL", "COMPUTE", java.util.List.of(), java.util.List.of());
            });
        when(configLoader.loadRuntimeMapping(eq(moduleDir), any(PipelineCompilerDiagnostics.class))).thenReturn(null);
        when(tpResolver.resolveTransport(eq("LOCAL"), any(PipelineCompilerDiagnostics.class)))
            .thenReturn(org.pipelineframework.processor.ir.PipelineTransport.LOCAL);
        when(tpResolver.resolvePlatform(eq("COMPUTE"), any(PipelineCompilerDiagnostics.class)))
            .thenReturn(org.pipelineframework.config.PlatformMode.COMPUTE);

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase(pathResolver, configLoader, tpResolver);
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));
        when(roundEnv.getElementsAnnotatedWith(org.pipelineframework.annotation.PipelineOrchestrator.class))
            .thenReturn(java.util.Set.of());
        when(roundEnv.getElementsAnnotatedWith(org.pipelineframework.annotation.PipelinePlugin.class))
            .thenReturn(java.util.Set.of());

        phase.execute(context);

        assertTrue(context.isTransportModeLocal(), "Transport mode should be LOCAL from processor option");
    }

    @Test
    void fourArgConstructorAcceptsCheckpointBoundaryValidator() {
        DiscoveryPathResolver pathResolver = new DiscoveryPathResolver();
        DiscoveryConfigLoader configLoader = new DiscoveryConfigLoader();
        TransportPlatformResolver tpResolver = new TransportPlatformResolver();
        CheckpointBoundaryValidator validator = new CheckpointBoundaryValidator();

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase(pathResolver, configLoader, tpResolver, validator);
        assertNotNull(phase);
        assertEquals("Pipeline Discovery Phase", phase.name());
    }

    @Test
    void fourArgConstructorRejectsNullCheckpointBoundaryValidator() {
        DiscoveryPathResolver pathResolver = new DiscoveryPathResolver();
        DiscoveryConfigLoader configLoader = new DiscoveryConfigLoader();
        TransportPlatformResolver tpResolver = new TransportPlatformResolver();

        assertThrows(NullPointerException.class,
            () -> new PipelineDiscoveryPhase(pathResolver, configLoader, tpResolver, null));
    }

    @Test
    void validateCheckpointBoundariesEmitsErrorDiagnosticOnFailure() throws Exception {
        Path yaml = tempDir.resolve("pipeline.yaml");
        // FUNCTION platform with subscription should fail checkpoint boundary validation
        Files.writeString(yaml, """
            version: 3
            appName: "Test"
            basePackage: "com.example"
            transport: "GRPC"
            platform: "FUNCTION"
            types:
              OrderRequest:
                fields: [[id, uuid]]
              OrderResponse:
                fields: [[id, uuid]]
            input:
              subscription:
                publication: "orders-ready"
            steps:
              - name: "Process Order"
                cardinality: "ONE_TO_ONE"
                input: OrderRequest
                output: OrderResponse
            """);
        Files.createDirectories(yaml.getParent().resolve("src/main/resources"));
        Files.writeString(yaml.getParent().resolve("src/main/resources/application.properties"),
            "pipeline.orchestrator.mode=QUEUE_ASYNC");
        when(processingEnv.getOptions()).thenReturn(Map.of("pipeline.config", yaml.toString()));

        PipelineDiscoveryPhase phase = new PipelineDiscoveryPhase();
        PipelineCompilationContext context = new PipelineCompilationContext(processingEnv, org.pipelineframework.processor.Jsr269SourceInventoryTestSupport.snapshot(roundEnv));

        assertThrows(RuntimeException.class, () -> phase.execute(context));

        verify(messager).printMessage(
            eq(Diagnostic.Kind.ERROR),
            contains("Failed to validate checkpoint boundary declarations"));
    }
}
