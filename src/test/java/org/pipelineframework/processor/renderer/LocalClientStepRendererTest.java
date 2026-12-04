package org.pipelineframework.processor.renderer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.processing.ProcessingEnvironment;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import com.squareup.javapoet.ClassName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.processor.ir.DeploymentRole;
import org.pipelineframework.processor.ir.ExecutionMode;
import org.pipelineframework.processor.ir.LocalBinding;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.ServiceApiKind;
import org.pipelineframework.processor.ir.StreamingShape;
import org.pipelineframework.processor.ir.TypeMapping;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class LocalClientStepRendererTest {

    @TempDir
    Path tempDir;

    @Test
    void forwardsPageOpenThroughLocalSourceClient() throws Exception {
        PipelineStepModel model = new PipelineStepModel.Builder()
            .serviceName("ProcessCsvPaymentsInputService")
            .generatedName("ProcessCsvPaymentsInput")
            .servicePackage("org.pipelineframework.csv.service")
            .serviceClassName(ClassName.get("org.pipelineframework.csv.service", "ProcessCsvPaymentsInputService"))
            .streamingShape(StreamingShape.UNARY_STREAMING)
            .executionMode(ExecutionMode.DEFAULT)
            .serviceApiKind(ServiceApiKind.BLOCKING_ITERATOR)
            .inputMapping(new TypeMapping(ClassName.get("org.pipelineframework.csv.domain", "CsvPaymentsInputFile"), null, false))
            .outputMapping(new TypeMapping(ClassName.get("org.pipelineframework.csv.domain", "PaymentRecord"), null, false))
            .enabledTargets(Set.of())
            .build();

        new LocalClientStepRenderer().render(new LocalBinding(model),
            Jsr269GenerationContext.create(null, tempDir, DeploymentRole.ORCHESTRATOR_CLIENT, Set.of(), null, null));

        String source = Files.readString(tempDir.resolve(
            "org/pipelineframework/csv/service/pipeline/ProcessCsvPaymentsInputLocalClientStep.java"));
        assertTrue(source.contains("PagedSourceOperation<CsvPaymentsInputFile, PaymentRecord>"));
        assertTrue(source.contains("PagedSourceOperation.class.cast(this.service)).openPage(request)"));
        assertTrue(source.contains("this.service.process(input)"));
    }

    @Test
    void generatedPagedAdaptersCompileWithFinalServiceWithoutPaging() throws Exception {
        PipelineStepModel model = new PipelineStepModel.Builder()
            .serviceName("FinalSource")
            .generatedName("FinalSource")
            .servicePackage("com.example.source")
            .serviceClassName(ClassName.get("com.example.source", "FinalSource"))
            .streamingShape(StreamingShape.UNARY_STREAMING)
            .executionMode(ExecutionMode.DEFAULT)
            .serviceApiKind(ServiceApiKind.BLOCKING_ITERATOR)
            .inputMapping(new TypeMapping(ClassName.get("com.example.source", "Input"), null, false))
            .outputMapping(new TypeMapping(ClassName.get("com.example.source", "Output"), null, false))
            .enabledTargets(Set.of())
            .build();
        var environment = mock(ProcessingEnvironment.class);
        new LocalClientStepRenderer().render(new LocalBinding(model),
            Jsr269GenerationContext.create(environment, tempDir, DeploymentRole.ORCHESTRATOR_CLIENT,
                Set.of(), null, null));
        new BlockingReactiveBridgeRenderer().render(model,
            Jsr269GenerationContext.create(environment, tempDir, DeploymentRole.PIPELINE_SERVER,
                Set.of(), null, null));

        Path sourceDir = tempDir.resolve("com/example/source");
        Files.createDirectories(sourceDir);
        Files.writeString(sourceDir.resolve("Input.java"), "package com.example.source; public record Input() {}");
        Files.writeString(sourceDir.resolve("Output.java"), "package com.example.source; public record Output() {}");
        Files.writeString(sourceDir.resolve("FinalSource.java"), """
            package com.example.source;
            public final class FinalSource {
                public io.smallrye.mutiny.Multi<Output> process(Input input) {
                    return io.smallrye.mutiny.Multi.createFrom().empty();
                }
                public java.util.Iterator<Output> iterateBlocking(Input input) {
                    return java.util.Collections.emptyIterator();
                }
            }
            """);
        Map<String, String> compileOnlyStubs = Map.of(
            "io/quarkus/arc/Unremovable.java",
                "package io.quarkus.arc; public @interface Unremovable {}",
            "jakarta/enterprise/context/Dependent.java",
                "package jakarta.enterprise.context; public @interface Dependent {}",
            "jakarta/enterprise/context/ApplicationScoped.java",
                "package jakarta.enterprise.context; public @interface ApplicationScoped {}",
            "jakarta/inject/Inject.java",
                "package jakarta.inject; public @interface Inject {}",
            "org/pipelineframework/step/ConfigurableStep.java",
                "package org.pipelineframework.step; public class ConfigurableStep {}",
            "org/pipelineframework/step/StepOneToMany.java",
                "package org.pipelineframework.step; public interface StepOneToMany<I,O> { io.smallrye.mutiny.Multi<O> applyOneToMany(I input); }",
            "org/pipelineframework/telemetry/LocalClientTracing.java",
                "package org.pipelineframework.telemetry; public final class LocalClientTracing {"
                    + " public static <T> io.smallrye.mutiny.Multi<T> traceMulti(String service, String method, io.smallrye.mutiny.Multi<T> source) { return source; } }",
            "org/pipelineframework/blocking/BlockingExecutionSupport.java",
                "package org.pipelineframework.blocking; public class BlockingExecutionSupport {"
                    + " public <T> io.smallrye.mutiny.Multi<T> emitIterator(boolean virtual, java.util.function.Supplier<java.util.Iterator<T>> items) {"
                    + " throw new UnsupportedOperationException(); } }"
        );
        for (var stub : compileOnlyStubs.entrySet()) {
            Path file = tempDir.resolve(stub.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, stub.getValue());
        }

        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null);
             var sources = Files.walk(tempDir)) {
            List<Path> javaSources = sources.filter(path -> path.toString().endsWith(".java")).toList();
            var units = manager.getJavaFileObjectsFromPaths(javaSources);
            boolean compiled = compiler.getTask(null, manager, diagnostics,
                List.of("-proc:none", "-classpath", System.getProperty("java.class.path"),
                    "-d", classesDir.toString()), null, units).call();
            assertTrue(compiled, () -> "Generated source did not compile: " + diagnostics.getDiagnostics());
        }
    }

    @Test
    void generatedSideEffectLocalClientDelegatesParallelismHintsAndStreamExecution() throws Exception {
        ClassName paymentRecord = ClassName.get("com.example.domain", "PaymentRecord");
        PipelineStepModel model = new PipelineStepModel.Builder()
            .serviceName("ObservePersistencePaymentRecordSideEffectService")
            .generatedName("PersistencePaymentRecordSideEffect")
            .servicePackage("com.example.service")
            .serviceClassName(ClassName.get("org.pipelineframework.plugin.persistence", "PersistenceService"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .executionMode(ExecutionMode.DEFAULT)
            .sideEffect(true)
            .inputMapping(new TypeMapping(paymentRecord, null, false))
            .outputMapping(new TypeMapping(paymentRecord, null, false))
            .enabledTargets(Set.of())
            .build();

        new LocalClientStepRenderer().render(new LocalBinding(model),
            Jsr269GenerationContext.create(null, tempDir, DeploymentRole.ORCHESTRATOR_CLIENT, Set.of(), null, null));

        Path generated = tempDir.resolve(
            "com/example/service/pipeline/PersistencePaymentRecordSideEffectLocalClientStep.java");
        String source = Files.readString(generated);
        assertTrue(source.contains("ParallelismHints"));
        assertTrue(source.contains("StepSideEffect<PaymentRecord>"));
        assertTrue(source.contains("hints.orderingRequirement()"));
        assertTrue(source.contains("hints.threadSafety()"));
        assertTrue(source.contains("supportsStreamExecution()"));
        assertTrue(source.contains("ReactiveStreamSideEffectService"));
        assertTrue(source.contains("applyStream(Multi<PaymentRecord> inputs)"));
        assertTrue(source.contains("LocalClientTracing.traceMulti"));

        // Verify the generated class compiles cleanly against the StepSideEffect + ParallelismHints contracts.
        Path domainDir = tempDir.resolve("com/example/domain");
        Path serviceDir = tempDir.resolve("com/example/service/pipeline");
        Files.createDirectories(domainDir);
        Files.createDirectories(serviceDir);
        Files.writeString(domainDir.resolve("PaymentRecord.java"),
            "package com.example.domain; public record PaymentRecord(String id) {}");
        Files.writeString(serviceDir.resolve("ObservePersistencePaymentRecordSideEffectService.java"), """
            package com.example.service.pipeline;
            import io.smallrye.mutiny.Uni;
            import org.pipelineframework.parallelism.OrderingRequirement;
            import org.pipelineframework.parallelism.ParallelismHints;
            import org.pipelineframework.parallelism.ThreadSafety;
            import org.pipelineframework.service.ReactiveSideEffectService;
            import com.example.domain.PaymentRecord;
            public class ObservePersistencePaymentRecordSideEffectService
                implements ReactiveSideEffectService<PaymentRecord>, ParallelismHints {
                @Override public Uni<PaymentRecord> process(PaymentRecord item) { return Uni.createFrom().item(item); }
                @Override public OrderingRequirement orderingRequirement() { return OrderingRequirement.RELAXED; }
                @Override public ThreadSafety threadSafety() { return ThreadSafety.SAFE; }
            }
            """);
        Map<String, String> stubs = Map.of(
            "io/quarkus/arc/Unremovable.java", "package io.quarkus.arc; public @interface Unremovable {}",
            "jakarta/enterprise/context/Dependent.java", "package jakarta.enterprise.context; public @interface Dependent {}",
            "jakarta/inject/Inject.java", "package jakarta.inject; public @interface Inject {}",
            "org/pipelineframework/cache/CacheReadBypass.java", "package org.pipelineframework.cache; public interface CacheReadBypass {}",
            "org/pipelineframework/cache/CacheKeyTarget.java", "package org.pipelineframework.cache; public interface CacheKeyTarget { Class<?> cacheKeyTargetType(); }",
            "org/pipelineframework/parallelism/ParallelismHints.java",
                "package org.pipelineframework.parallelism; public interface ParallelismHints { OrderingRequirement orderingRequirement(); ThreadSafety threadSafety(); }",
            "org/pipelineframework/step/ConfigurableStep.java", "package org.pipelineframework.step; public class ConfigurableStep {}",
            "org/pipelineframework/step/StepOneToOne.java",
                "package org.pipelineframework.step; public interface StepOneToOne<I, O> { io.smallrye.mutiny.Uni<O> applyOneToOne(I input); }",
            "org/pipelineframework/step/StepSideEffect.java",
                "package org.pipelineframework.step; public interface StepSideEffect<I> extends StepOneToOne<I, I> {"
                    + " default boolean supportsStreamExecution() { return false; }"
                    + " default io.smallrye.mutiny.Multi<I> applyStream(io.smallrye.mutiny.Multi<I> inputs) { return inputs; } }",
            "org/pipelineframework/telemetry/LocalClientTracing.java",
                "package org.pipelineframework.telemetry; public final class LocalClientTracing {"
                    + " public static <T> io.smallrye.mutiny.Uni<T> traceUnary(String s, String m, io.smallrye.mutiny.Uni<T> u) { return u; }"
                    + " public static <T> io.smallrye.mutiny.Multi<T> traceMulti(String s, String m, io.smallrye.mutiny.Multi<T> u) { return u; } }"
        );
        for (var stub : stubs.entrySet()) {
            Path file = tempDir.resolve(stub.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, stub.getValue());
        }

        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        Path classesDir = Files.createDirectories(tempDir.resolve("classes-side-effect"));
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null);
             var sources = Files.walk(tempDir)) {
            List<Path> javaSources = sources.filter(path -> path.toString().endsWith(".java")).toList();
            var units = manager.getJavaFileObjectsFromPaths(javaSources);
            boolean compiled = compiler.getTask(null, manager, diagnostics,
                List.of("-proc:none", "-classpath", System.getProperty("java.class.path"),
                    "-d", classesDir.toString()), null, units).call();
            assertTrue(compiled, () -> "Generated side-effect local step did not compile: " + diagnostics.getDiagnostics());
        }
    }
}
