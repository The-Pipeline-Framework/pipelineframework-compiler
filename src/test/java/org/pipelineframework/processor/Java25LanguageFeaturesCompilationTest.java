/*
 * Copyright (c) 2026 Mariano Barcia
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

package org.pipelineframework.processor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.lang.model.SourceVersion;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link PipelineStepProcessor} JDK 25 readiness alongside Java 21 bytecode compatibility:
 * dynamic {@link SourceVersion#latestSupported()} reporting, {@code pipeline.tpl} projection,
 * code generation, and zero compiler warnings when compiling user code that uses finalized
 * Java 22–25 language features (unnamed variables/patterns, stream gatherers, flexible constructor
 * bodies, and module imports).
 */
class Java25LanguageFeaturesCompilationTest {

    @TempDir
    Path tempDir;

    @Test
    void processorReportsLatestSupportedSourceVersionAtLeastJava21() {
        PipelineStepProcessor processor = new PipelineStepProcessor();
        SourceVersion supported = processor.getSupportedSourceVersion();
        assertEquals(SourceVersion.latestSupported(), supported);
        assertTrue(supported.compareTo(SourceVersion.RELEASE_21) >= 0,
            "Expected supported source version >= RELEASE_21, got " + supported);
    }

    @Test
    void compilesPipelineTplWithRelease21AndZeroWarnings() throws Exception {
        Path tpl = writeTpl(tempDir, "Java21CompatApp", "com.example.java21compat");
        Path domainSrc = writeSource(tempDir.resolve("src"),
            "com/example/java21compat/domain/OrderInput.java",
            """
            package com.example.java21compat.domain;
            public record OrderInput(String orderId, int amount) {}
            """);
        Path outputSrc = writeSource(tempDir.resolve("src"),
            "com/example/java21compat/domain/OrderSummary.java",
            """
            package com.example.java21compat.domain;
            public record OrderSummary(String orderId, int total) {}
            """);
        Path serviceSrc = writeSource(tempDir.resolve("src"),
            "com/example/java21compat/service/SummarizeOrderService.java",
            """
            package com.example.java21compat.service;
            import com.example.java21compat.domain.OrderInput;
            import com.example.java21compat.domain.OrderSummary;
            import io.smallrye.mutiny.Uni;
            import org.pipelineframework.service.ReactiveService;

            public class SummarizeOrderService implements ReactiveService<OrderInput, OrderSummary> {
                @Override
                public Uni<OrderSummary> process(OrderInput input) {
                    return Uni.createFrom().item(new OrderSummary(input.orderId(), input.amount()));
                }
            }
            """);

        Path orchestratorSrc = writeSource(tempDir.resolve("src"),
            "com/example/java21compat/OrchestratorMarker.java",
            """
            package com.example.java21compat;
            import org.pipelineframework.annotation.PipelineOrchestrator;
            @PipelineOrchestrator
            public final class OrchestratorMarker {}
            """);

        DiagnosticCollector<JavaFileObject> diagnostics = compileWithProcessor(
            tempDir, tpl, List.of("--release", "21"),
            List.of(domainSrc, outputSrc, serviceSrc, orchestratorSrc));

        assertZeroWarnings(diagnostics);
        assertTrue(Files.exists(tempDir.resolve("classes/META-INF/pipeline/order.json")),
            "Expected META-INF/pipeline/order.json");
        assertTrue(Files.exists(tempDir.resolve("classes/META-INF/pipeline/pipeline-contract.json")),
            "Expected META-INF/pipeline/pipeline-contract.json");
        DiagnosticCollector<JavaFileObject> generatedDiagnostics = compileGeneratedAdapters(
            tempDir, List.of("--release", "21"));
        assertZeroWarnings(generatedDiagnostics);
    }

    @Test
    @EnabledForJreRange(min = JRE.JAVA_25)
    void compilesPipelineTplAndUserCodeUsingJava22To25FinalizedFeaturesWithZeroWarnings() throws Exception {
        Path tpl = writeTpl(tempDir, "Java25ModernApp", "com.example.java25modern");

        // Uses JEP 511 (module import declarations) + JEP 513 (flexible constructor bodies)
        // + JEP 456 (unnamed variables & patterns) + JEP 485 (Stream Gatherers).
        Path baseServiceSrc = writeSource(tempDir.resolve("src"),
            "com/example/java25modern/service/BaseOrderProcessor.java",
            """
            package com.example.java25modern.service;

            import module java.base;

            public abstract class BaseOrderProcessor {
                private final String label;

                protected BaseOrderProcessor(String label) {
                    this.label = Objects.requireNonNull(label, "label");
                }

                protected String label() {
                    return label;
                }
            }
            """);

        Path domainSrc = writeSource(tempDir.resolve("src"),
            "com/example/java25modern/domain/OrderInput.java",
            """
            package com.example.java25modern.domain;

            import module java.base;

            public record OrderInput(String orderId, int amount) {
                public OrderInput {
                    if (orderId == null || orderId.isBlank()) {
                        throw new IllegalArgumentException("orderId required");
                    }
                }
            }
            """);

        Path outputSrc = writeSource(tempDir.resolve("src"),
            "com/example/java25modern/domain/OrderSummary.java",
            """
            package com.example.java25modern.domain;

            public record OrderSummary(String orderId, int total) {}
            """);

        Path serviceSrc = writeSource(tempDir.resolve("src"),
            "com/example/java25modern/service/SummarizeOrderService.java",
            """
            package com.example.java25modern.service;

            import module java.base;
            import com.example.java25modern.domain.OrderInput;
            import com.example.java25modern.domain.OrderSummary;
            import io.smallrye.mutiny.Uni;
            import org.pipelineframework.service.ReactiveService;

            public class SummarizeOrderService extends BaseOrderProcessor
                implements ReactiveService<OrderInput, OrderSummary> {

                public SummarizeOrderService() {
                    String normalized = "java25-modern".trim();
                    if (normalized.isEmpty()) {
                        throw new IllegalStateException("empty label");
                    }
                    super(normalized);
                }

                @Override
                public Uni<OrderSummary> process(OrderInput input) {
                    // JEP 456: unnamed pattern variable '_'
                    String id = switch (input) {
                        case OrderInput(String orderId, _) -> orderId;
                    };
                    // JEP 485: Stream Gatherers
                    List<List<Integer>> windows = Stream.of(input.amount(), 1, 2, 3)
                        .gather(Gatherers.windowFixed(2))
                        .toList();
                    int sum = 0;
                    for (var _ : windows) {
                        sum += input.amount();
                    }
                    return Uni.createFrom().item(new OrderSummary(id + ":" + label(), sum));
                }
            }
            """);

        Path orchestratorSrc = writeSource(tempDir.resolve("src"),
            "com/example/java25modern/OrchestratorMarker.java",
            """
            package com.example.java25modern;
            import org.pipelineframework.annotation.PipelineOrchestrator;
            @PipelineOrchestrator
            public final class OrchestratorMarker {}
            """);

        DiagnosticCollector<JavaFileObject> diagnostics = compileWithProcessor(
            tempDir, tpl, List.of("--release", "25"),
            List.of(baseServiceSrc, domainSrc, outputSrc, serviceSrc, orchestratorSrc));

        assertZeroWarnings(diagnostics);
        assertTrue(Files.exists(tempDir.resolve("classes/META-INF/pipeline/order.json")),
            "Expected compiler to emit META-INF/pipeline/order.json under JDK 25");
        assertTrue(Files.exists(tempDir.resolve("classes/META-INF/pipeline/pipeline-contract.json")),
            "Expected compiler to emit META-INF/pipeline/pipeline-contract.json under JDK 25");
        assertTrue(Files.exists(tempDir.resolve("classes/com/example/java25modern/service/SummarizeOrderService.class")),
            "Expected Java 25 user service class to compile cleanly alongside PipelineStepProcessor");
        DiagnosticCollector<JavaFileObject> generatedDiagnostics = compileGeneratedAdapters(
            tempDir, List.of("--release", "25"));
        assertZeroWarnings(generatedDiagnostics);
    }

    private static Path writeTpl(Path dir, String appName, String basePackage) throws Exception {
        Path tpl = dir.resolve("pipeline.tpl");
        Files.writeString(tpl, """
            module %s
            app "%s" via local on compute

            java %s.domain
              record OrderInput
                orderId: string
                amount: int32
              record OrderSummary
                orderId: string
                total: int32

            bind SummarizeOrderService = java %s.service.SummarizeOrderService

            pipeline of OrderSummary: main
              summarizeOrder OrderInput terminal
            """.formatted(basePackage, appName, basePackage, basePackage));
        return tpl;
    }

    private static Path writeSource(Path srcRoot, String relativePath, String content) throws Exception {
        Path target = srcRoot.resolve(relativePath);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
        return target;
    }

    private static DiagnosticCollector<JavaFileObject> compileWithProcessor(
        Path dir,
        Path tpl,
        List<String> releaseOptions,
        List<Path> sources
    ) throws Exception {
        Path classes = Files.createDirectories(dir.resolve("classes"));
        Path generated = Files.createDirectories(dir.resolve("target/generated-sources/pipeline"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK javac compiler must be available");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var options = new java.util.ArrayList<String>(releaseOptions);
        options.addAll(List.of(
            "-classpath", System.getProperty("java.class.path"),
            "-d", classes.toString(),
            "-Apipeline.config=" + tpl,
            "-Apipeline.module=app",
            "-Apipeline.moduleDir=" + dir,
            "-Apipeline.generatedSourcesDir=" + generated,
            "-Apipeline.orchestrator.generate=true",
            "-Atpf.census.enabled=false"
        ));
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null)) {
            var task = compiler.getTask(
                null, manager, diagnostics, options, null, manager.getJavaFileObjectsFromPaths(sources));
            task.setProcessors(List.of(new PipelineStepProcessor()));
            boolean ok = task.call();
            assertTrue(ok, () -> "Compilation failed: " + diagnostics.getDiagnostics());
        }
        return diagnostics;
    }

    private static DiagnosticCollector<JavaFileObject> compileGeneratedAdapters(
        Path dir,
        List<String> releaseOptions
    ) throws Exception {
        Path generatedDir = dir.resolve("target/generated-sources/pipeline");
        List<Path> generatedSources;
        try (var walk = Files.walk(generatedDir)) {
            generatedSources = walk.filter(path -> path.toString().endsWith(".java")).toList();
        }
        assertFalse(generatedSources.isEmpty(), "Expected compiler to generate Java adapter sources");

        Path stubsRoot = dir.resolve("stubs");
        List<Path> stubs = List.of(
            writeSource(stubsRoot, "io/quarkus/arc/Unremovable.java",
                "package io.quarkus.arc; public @interface Unremovable {}"),
            writeSource(stubsRoot, "jakarta/enterprise/context/Dependent.java",
                "package jakarta.enterprise.context; public @interface Dependent {}"),
            writeSource(stubsRoot, "jakarta/enterprise/context/ApplicationScoped.java",
                "package jakarta.enterprise.context; public @interface ApplicationScoped {}"),
            writeSource(stubsRoot, "jakarta/inject/Inject.java",
                "package jakarta.inject; public @interface Inject {}"),
            writeSource(stubsRoot, "jakarta/inject/Singleton.java",
                "package jakarta.inject; public @interface Singleton {}"),
            writeSource(stubsRoot, "org/pipelineframework/step/ConfigurableStep.java",
                "package org.pipelineframework.step; public abstract class ConfigurableStep {}"),
            writeSource(stubsRoot, "org/pipelineframework/step/StepOneToOne.java",
                "package org.pipelineframework.step; public interface StepOneToOne<I, O> { io.smallrye.mutiny.Uni<O> applyOneToOne(I in); }"),
            writeSource(stubsRoot, "org/pipelineframework/telemetry/LocalClientTracing.java",
                "package org.pipelineframework.telemetry; public final class LocalClientTracing { public static <T> io.smallrye.mutiny.Uni<T> traceUnary(String service, String method, io.smallrye.mutiny.Uni<T> uni) { return uni; } }")
        );

        Path generatedClasses = Files.createDirectories(dir.resolve("generated-classes"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var allSources = new java.util.ArrayList<Path>(stubs);
        allSources.addAll(generatedSources);
        var options = new java.util.ArrayList<String>(releaseOptions);
        options.addAll(List.of(
            "-proc:none",
            "-classpath", System.getProperty("java.class.path") + java.io.File.pathSeparator + dir.resolve("classes"),
            "-d", generatedClasses.toString()
        ));
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null)) {
            var task = compiler.getTask(
                null, manager, diagnostics, options, null, manager.getJavaFileObjectsFromPaths(allSources));
            boolean ok = task.call();
            assertTrue(ok, () -> "Generated adapter compilation failed: " + diagnostics.getDiagnostics());
        }
        return diagnostics;
    }

    private static void assertZeroWarnings(DiagnosticCollector<JavaFileObject> diagnostics) {
        List<Diagnostic<? extends JavaFileObject>> warnings = diagnostics.getDiagnostics().stream()
            .filter(d -> d.getKind() == Diagnostic.Kind.WARNING
                || d.getKind() == Diagnostic.Kind.MANDATORY_WARNING)
            .toList();
        assertTrue(warnings.isEmpty(), () -> "Expected 0 compiler warnings, got: " + warnings);
    }
}
