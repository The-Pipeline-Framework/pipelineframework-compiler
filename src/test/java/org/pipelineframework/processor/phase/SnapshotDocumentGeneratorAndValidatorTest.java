/*
 * Copyright (c) 2023-2026 Mariano Barcia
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import com.squareup.javapoet.ClassName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.PipelineCompilerDiagnostics;
import org.pipelineframework.processor.PipelineCompilerOptions;
import org.pipelineframework.processor.ir.AspectPosition;
import org.pipelineframework.processor.ir.AspectScope;
import org.pipelineframework.processor.ir.DeploymentRole;
import org.pipelineframework.processor.ir.PipelineAspectModel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SnapshotDocumentGeneratorAndValidatorTest {

    @TempDir
    Path tempDir;

    @Test
    void validatesAndGeneratesCompilableAdapterForRichNestedRecordWithUnionAndOptional() throws Exception {
        String address = """
            package com.example.doc;

            public record Address(String city, String country) {}
            """;
        String outcome = """
            package com.example.doc;

            import java.math.BigDecimal;

            public sealed interface PaymentOutcome permits ApprovedOutcome, RejectedOutcome {}
            """;
        String approved = """
            package com.example.doc;

            import java.math.BigDecimal;

            public record ApprovedOutcome(String authCode, BigDecimal fee) implements PaymentOutcome {}
            """;
        String rejected = """
            package com.example.doc;

            public record RejectedOutcome(String reason) implements PaymentOutcome {}
            """;
        String order = """
            package com.example.doc;

            import java.math.BigDecimal;
            import java.time.Instant;
            import java.util.Currency;
            import java.util.List;
            import java.util.Map;
            import java.util.Optional;
            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotCollection;
            import org.pipelineframework.persistence.annotation.SnapshotField;

            @SnapshotCollection("customer_orders")
            public record CustomerOrder(
                UUID id,
                String customerId,
                BigDecimal amount,
                Currency currency,
                Instant createdAt,
                Optional<String> memo,
                Address shippingAddress,
                List<String> tags,
                Map<String, String> attributes,
                @SnapshotField("finalOutcome") PaymentOutcome outcome
            ) {}
            """;

        Path outDir = tempDir.resolve("gen-rich");
        List<String> errors = runWithJavac(
            Map.of(
                "com/example/doc/Address.java", address,
                "com/example/doc/PaymentOutcome.java", outcome,
                "com/example/doc/ApprovedOutcome.java", approved,
                "com/example/doc/RejectedOutcome.java", rejected,
                "com/example/doc/CustomerOrder.java", order),
            "com.example.doc.CustomerOrder",
            outDir);

        assertTrue(errors.isEmpty(), "Expected zero validation errors, got: " + errors);

        Path adapterFile = outDir.resolve("com/example/doc/CustomerOrderSnapshotDocumentAdapter.java");
        assertTrue(Files.exists(adapterFile), "Expected generated SnapshotDocumentAdapter");
        String adapter = Files.readString(adapterFile, StandardCharsets.UTF_8);
        assertTrue(adapter.contains("implements SnapshotDocumentAdapter<CustomerOrder>"));
        assertTrue(adapter.contains("new DocumentCollectionSpec(\"customer_orders\""));
        assertTrue(adapter.contains("sink.putUuid(\"_id\", pkValue)"));
        assertTrue(adapter.contains("sink.putString(\"customerId\", value.customerId())"));
        assertTrue(adapter.contains("sink.putDecimal(\"amount\", value.amount())"));
        assertTrue(adapter.contains("BuiltInDocumentCodecs.putCurrency(sink, \"currency\", value.currency())"));
        assertTrue(adapter.contains("sink.putInstant(\"createdAt\", value.createdAt())"));
        assertTrue(adapter.contains("if (opt_1 != null && opt_1.isPresent())"));
        assertTrue(adapter.contains("case ApprovedOutcome"));
        assertTrue(adapter.contains("\"_type\", \"ApprovedOutcome\""));
        assertTrue(adapter.contains("\"finalOutcome\""));
        assertFalse(adapter.contains("sink.putUuid(\"id\""), "Single conventional id must not duplicate in bindFields");
    }

    @Test
    void supportsCompositeSnapshotIdAndCustomDocumentCodec() throws Exception {
        String money = """
            package com.example.doc;

            public record Money(long minorUnits, String currency) {}
            """;
        String codec = """
            package com.example.doc;

            import java.util.Optional;
            import org.pipelineframework.persistence.document.DocumentCodec;

            public final class MoneyCodec implements DocumentCodec<Money, String> {
                @Override public Class<Money> domainType() { return Money.class; }
                @Override public Optional<String> encode(Money value) {
                    return Optional.of(value.minorUnits() + ":" + value.currency());
                }
            }
            """;
        String entry = """
            package com.example.doc;

            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotField;
            import org.pipelineframework.persistence.annotation.SnapshotId;

            public record LedgerDocument(
                @SnapshotId String tenantId,
                @SnapshotId UUID entryId,
                @SnapshotField(codec = MoneyCodec.class) Money amount
            ) {}
            """;

        Path outDir = tempDir.resolve("gen-composite");
        List<String> errors = runWithJavac(
            Map.of(
                "com/example/doc/Money.java", money,
                "com/example/doc/MoneyCodec.java", codec,
                "com/example/doc/LedgerDocument.java", entry),
            "com.example.doc.LedgerDocument",
            outDir);

        assertTrue(errors.isEmpty(), "Expected zero validation errors, got: " + errors);
        String adapter = Files.readString(
            outDir.resolve("com/example/doc/LedgerDocumentSnapshotDocumentAdapter.java"), StandardCharsets.UTF_8);
        assertTrue(adapter.contains("sink.putDocument(\"_id\", idSink ->"));
        assertTrue(adapter.contains("idSink.putString(\"tenantId\""));
        assertTrue(adapter.contains("idSink.putUuid(\"entryId\""));
        assertTrue(adapter.contains("sink.putString(\"tenantId\", value.tenantId())"));
        assertTrue(adapter.contains("BuiltInDocumentCodecs.putWithCodec(sink, \"amount\", codec1, value.amount())"));
    }

    @Test
    void rejectsMissingPrimaryKeyCyclicReferenceAndNonStringMapKey() throws Exception {
        String noKey = """
            package com.example.doc;
            public record MissingKey(String name) {}
            """;
        List<String> noKeyErrors = runWithJavac(
            Map.of("com/example/doc/MissingKey.java", noKey),
            "com.example.doc.MissingKey",
            tempDir.resolve("gen-nokey"));
        assertTrue(noKeyErrors.stream().anyMatch(e -> e.contains("must declare a primary key")),
            "Expected missing PK error, got: " + noKeyErrors);

        String cyclic = """
            package com.example.doc;
            import java.util.UUID;
            public record CyclicNode(UUID id, CyclicNode next) {}
            """;
        List<String> cycleErrors = runWithJavac(
            Map.of("com/example/doc/CyclicNode.java", cyclic),
            "com.example.doc.CyclicNode",
            tempDir.resolve("gen-cycle"));
        assertTrue(cycleErrors.stream().anyMatch(e -> e.contains("Cyclic document snapshot reference")),
            "Expected cycle error, got: " + cycleErrors);

        String intMap = """
            package com.example.doc;
            import java.util.Map;
            import java.util.UUID;
            public record BadMapDoc(UUID id, Map<Integer, String> lookup) {}
            """;
        List<String> mapErrors = runWithJavac(
            Map.of("com/example/doc/BadMapDoc.java", intMap),
            "com.example.doc.BadMapDoc",
            tempDir.resolve("gen-badmap"));
        assertTrue(mapErrors.stream().anyMatch(e -> e.contains("must have String keys")),
            "Expected String-key map error, got: " + mapErrors);
    }

    @Test
    void supportsSnapshotTtlForInstantOffsetDateTimeLongAndOptional() throws Exception {
        String instantTtl = """
            package com.example.doc;

            import java.time.Instant;
            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotTtl;

            public record EphemeralSession(
                UUID id,
                String userId,
                @SnapshotTtl Instant expiresAt
            ) {}
            """;
        Path instantOut = tempDir.resolve("gen-ttl-instant");
        List<String> instantErrors = runWithJavac(
            Map.of("com/example/doc/EphemeralSession.java", instantTtl),
            "com.example.doc.EphemeralSession",
            instantOut);
        assertTrue(instantErrors.isEmpty(), "Expected zero validation errors, got: " + instantErrors);
        String instantAdapter = Files.readString(
            instantOut.resolve("com/example/doc/EphemeralSessionSnapshotDocumentAdapter.java"), StandardCharsets.UTF_8);
        assertTrue(instantAdapter.contains("Optional.of(\"expiresAt\")"));
        assertTrue(instantAdapter.contains("sink.putTtlEpochSeconds(\"expiresAt\""));
        assertTrue(instantAdapter.contains(".getEpochSecond()"));

        String optionalOffsetTtl = """
            package com.example.doc;

            import java.time.OffsetDateTime;
            import java.util.Optional;
            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotTtl;

            public record OptionalTtlDoc(
                UUID id,
                @SnapshotTtl("expire_epoch") Optional<OffsetDateTime> retentionUntil
            ) {}
            """;
        Path optOut = tempDir.resolve("gen-ttl-opt");
        List<String> optErrors = runWithJavac(
            Map.of("com/example/doc/OptionalTtlDoc.java", optionalOffsetTtl),
            "com.example.doc.OptionalTtlDoc",
            optOut);
        assertTrue(optErrors.isEmpty(), "Expected zero validation errors, got: " + optErrors);
        String optAdapter = Files.readString(
            optOut.resolve("com/example/doc/OptionalTtlDocSnapshotDocumentAdapter.java"), StandardCharsets.UTF_8);
        assertTrue(optAdapter.contains("Optional.of(\"expire_epoch\")"));
        assertTrue(optAdapter.contains("sink.putTtlEpochSeconds(\"expire_epoch\""));
        assertTrue(optAdapter.contains(".toEpochSecond()"));

        String primitiveLongTtl = """
            package com.example.doc;

            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotTtl;

            public record EpochLongDoc(UUID id, @SnapshotTtl long ttl) {}
            """;
        Path longOut = tempDir.resolve("gen-ttl-long");
        List<String> longErrors = runWithJavac(
            Map.of("com/example/doc/EpochLongDoc.java", primitiveLongTtl),
            "com.example.doc.EpochLongDoc",
            longOut);
        assertTrue(longErrors.isEmpty(), "Expected zero validation errors, got: " + longErrors);
        String longAdapter = Files.readString(
            longOut.resolve("com/example/doc/EpochLongDocSnapshotDocumentAdapter.java"), StandardCharsets.UTF_8);
        assertTrue(longAdapter.contains("Optional.of(\"ttl\")"));
        assertTrue(longAdapter.contains("sink.putTtlEpochSeconds(\"ttl\", value.ttl())"));
    }

    @Test
    void rejectsInvalidSnapshotTtlDeclarations() throws Exception {
        String duplicateTtl = """
            package com.example.doc;
            import java.time.Instant;
            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotTtl;
            public record TwoTtls(UUID id, @SnapshotTtl Instant first, @SnapshotTtl Instant second) {}
            """;
        List<String> dupErrors = runWithJavac(
            Map.of("com/example/doc/TwoTtls.java", duplicateTtl),
            "com.example.doc.TwoTtls",
            tempDir.resolve("gen-ttl-dup"));
        assertTrue(dupErrors.stream().anyMatch(e -> e.contains("multiple @SnapshotTtl")),
            "Expected duplicate @SnapshotTtl error, got: " + dupErrors);

        String ttlOnId = """
            package com.example.doc;
            import org.pipelineframework.persistence.annotation.SnapshotId;
            import org.pipelineframework.persistence.annotation.SnapshotTtl;
            public record IdAsTtl(@SnapshotId @SnapshotTtl long id) {}
            """;
        List<String> idErrors = runWithJavac(
            Map.of("com/example/doc/IdAsTtl.java", ttlOnId),
            "com.example.doc.IdAsTtl",
            tempDir.resolve("gen-ttl-id"));
        assertTrue(idErrors.stream().anyMatch(e -> e.contains("@SnapshotTtl cannot be combined with primary-key")),
            "Expected ID+TTL error, got: " + idErrors);

        String stringTtl = """
            package com.example.doc;
            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotTtl;
            public record StringTtl(UUID id, @SnapshotTtl String expiresAt) {}
            """;
        List<String> typeErrors = runWithJavac(
            Map.of("com/example/doc/StringTtl.java", stringTtl),
            "com.example.doc.StringTtl",
            tempDir.resolve("gen-ttl-type"));
        assertTrue(typeErrors.stream().anyMatch(e -> e.contains("Unsupported @SnapshotTtl type")),
            "Expected unsupported TTL type error, got: " + typeErrors);

        String nestedChild = """
            package com.example.doc;
            import java.time.Instant;
            import org.pipelineframework.persistence.annotation.SnapshotTtl;
            public record NestedMeta(@SnapshotTtl Instant expiresAt) {}
            """;
        String parentDoc = """
            package com.example.doc;
            import java.util.UUID;
            public record ParentWithNestedTtl(UUID id, NestedMeta meta) {}
            """;
        List<String> nestedErrors = runWithJavac(
            Map.of(
                "com/example/doc/NestedMeta.java", nestedChild,
                "com/example/doc/ParentWithNestedTtl.java", parentDoc),
            "com.example.doc.ParentWithNestedTtl",
            tempDir.resolve("gen-ttl-nested"));
        assertTrue(nestedErrors.stream().anyMatch(e -> e.contains("only supported on top-level")),
            "Expected nested TTL error, got: " + nestedErrors);

        String computedRecordMethod = """
            package com.example.doc;
            import java.time.Instant;
            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotTtl;
            public record ComputedTtlRecord(UUID id) {
                @SnapshotTtl public Instant expiresAt() { return Instant.EPOCH; }
            }
            """;
        List<String> computedErrors = runWithJavac(
            Map.of("com/example/doc/ComputedTtlRecord.java", computedRecordMethod),
            "com.example.doc.ComputedTtlRecord",
            tempDir.resolve("gen-ttl-computed"));
        assertTrue(computedErrors.stream().anyMatch(e -> e.contains("must be declared on a record component")),
            "Expected computed record method TTL error, got: " + computedErrors);

        String conflictingNames = """
            package com.example.doc;
            import java.time.Instant;
            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotField;
            import org.pipelineframework.persistence.annotation.SnapshotTtl;
            public record ConflictTtl(UUID id, @SnapshotField("a") @SnapshotTtl("b") Instant expiresAt) {}
            """;
        List<String> conflictErrors = runWithJavac(
            Map.of("com/example/doc/ConflictTtl.java", conflictingNames),
            "com.example.doc.ConflictTtl",
            tempDir.resolve("gen-ttl-conflict"));
        assertTrue(conflictErrors.stream().anyMatch(e -> e.contains("Conflicting document field names")),
            "Expected conflicting name error, got: " + conflictErrors);
    }

    @Test
    void persistenceBackendSelectorHonorsExplicitBackendAndProviderOptions() {
        PipelineCompilationContext mongoBackend = mock(PipelineCompilationContext.class);
        when(mongoBackend.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(Map.of("persistence.backend", "mongodb")));
        assertEquals(new PersistenceBackendSelector.Selection(false, true), PersistenceBackendSelector.resolve(mongoBackend));

        PipelineCompilationContext dynamoBackend = mock(PipelineCompilationContext.class);
        when(dynamoBackend.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(Map.of("persistence.backend", "dynamodb")));
        assertEquals(new PersistenceBackendSelector.Selection(false, true), PersistenceBackendSelector.resolve(dynamoBackend));

        PipelineCompilationContext mongoProvider = mock(PipelineCompilationContext.class);
        when(mongoProvider.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(Map.of(
            "persistence.provider.class", PersistenceBackendSelector.MONGO_PROVIDER_FQCN)));
        assertEquals(new PersistenceBackendSelector.Selection(false, true), PersistenceBackendSelector.resolve(mongoProvider));

        PipelineCompilationContext dynamoProvider = mock(PipelineCompilationContext.class);
        when(dynamoProvider.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(Map.of(
            "persistence.provider.class", PersistenceBackendSelector.DYNAMODB_PROVIDER_FQCN)));
        assertEquals(new PersistenceBackendSelector.Selection(false, true), PersistenceBackendSelector.resolve(dynamoProvider));

        PipelineCompilationContext dynamoSimple = mock(PipelineCompilationContext.class);
        when(dynamoSimple.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(Map.of(
            "persistence.provider.class", "DynamoDbPersistenceProvider")));
        assertEquals(new PersistenceBackendSelector.Selection(false, true), PersistenceBackendSelector.resolve(dynamoSimple));

        PipelineCompilationContext allBackends = mock(PipelineCompilationContext.class);
        when(allBackends.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(Map.of("persistence.backend", "all")));
        assertEquals(new PersistenceBackendSelector.Selection(true, true), PersistenceBackendSelector.resolve(allBackends));

        PipelineCompilationContext customProvider = mock(PipelineCompilationContext.class);
        when(customProvider.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(Map.of(
            "persistence.provider.class", "com.example.CustomPersistenceProvider")));
        assertEquals(new PersistenceBackendSelector.Selection(false, false), PersistenceBackendSelector.resolve(customProvider));
    }

    private List<String> runWithJavac(
        Map<String, String> sources,
        String targetFqcn,
        Path outputDir
    ) throws Exception {
        Path srcRoot = Files.createTempDirectory(tempDir, "src-");
        Path classesRoot = Files.createTempDirectory(tempDir, "cls-");
        List<Path> files = new ArrayList<>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Path file = srcRoot.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
            files.add(file);
        }

        List<String> recordedErrors = new ArrayList<>();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(files);
            List<String> options = List.of(
                "-d", classesRoot.toString(),
                "-classpath", System.getProperty("java.class.path"));
            JavaCompiler.CompilationTask task = compiler.getTask(null, fm, null, options, null, units);
            task.setProcessors(List.of(new AbstractProcessor() {
                private boolean ran;

                @Override
                public Set<String> getSupportedAnnotationTypes() {
                    return Set.of("*");
                }

                @Override
                public SourceVersion getSupportedSourceVersion() {
                    return SourceVersion.latestSupported();
                }

                @Override
                public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
                    if (ran || roundEnv.processingOver()) {
                        return false;
                    }
                    ran = true;
                    PipelineCompilationContext ctx = mock(PipelineCompilationContext.class);
                    PipelineCompilerDiagnostics diagnostics = mock(PipelineCompilerDiagnostics.class);
                    when(ctx.getProcessingEnv()).thenReturn(processingEnv);
                    when(ctx.getCompilerDiagnostics()).thenReturn(diagnostics);
                    when(ctx.isPluginHost()).thenReturn(true);
                    org.mockito.Mockito.doAnswer(inv -> {
                        recordedErrors.add(inv.getArgument(0));
                        return null;
                    }).when(diagnostics).error(org.mockito.ArgumentMatchers.anyString());

                    PipelineAspectModel aspect = new PipelineAspectModel(
                        "persistence",
                        AspectScope.GLOBAL,
                        AspectPosition.AFTER_STEP,
                        0,
                        Map.of("pluginImplementationClass", "org.pipelineframework.plugin.persistence.PersistenceService"),
                        List.of(targetFqcn));
                    when(ctx.getAspectModels()).thenReturn(List.of(aspect));

                    new SnapshotDocumentValidator().validate(ctx);
                    if (recordedErrors.isEmpty()) {
                        new SnapshotDocumentAdapterGenerator().generateIfSupported(
                            ctx,
                            ClassName.bestGuess(targetFqcn),
                            ClassName.bestGuess(targetFqcn).packageName(),
                            DeploymentRole.PLUGIN_SERVER,
                            outputDir);
                    }
                    return false;
                }
            }));
            assertTrue(task.call(), "javac compilation should succeed");
            if (recordedErrors.isEmpty() && Files.exists(outputDir)) {
                List<Path> generatedSources;
                try (var stream = Files.walk(outputDir)) {
                    generatedSources = stream.filter(path -> path.toString().endsWith(".java")).toList();
                }
                if (!generatedSources.isEmpty()) {
                    Path stubRoot = Files.createTempDirectory(tempDir, "stub-");
                    List<Path> stubFiles = writeCompileCheckStubs(stubRoot);
                    List<Path> allGenFiles = new ArrayList<>(generatedSources);
                    allGenFiles.addAll(stubFiles);
                    Path generatedClasses = Files.createTempDirectory(tempDir, "gen-cls-");
                    List<String> genOptions = List.of(
                        "-d", generatedClasses.toString(),
                        "-classpath", classesRoot + java.io.File.pathSeparator + System.getProperty("java.class.path"));
                    Iterable<? extends JavaFileObject> genUnits = fm.getJavaFileObjectsFromPaths(allGenFiles);
                    DiagnosticCollector<JavaFileObject> genDiags = new DiagnosticCollector<>();
                    Boolean compiled = compiler.getTask(null, fm, genDiags, genOptions, null, genUnits).call();
                    assertTrue(Boolean.TRUE.equals(compiled),
                        "Expected generated SnapshotDocumentAdapter to compile cleanly, diagnostics: " + genDiags.getDiagnostics());
                }
            }
        }
        return recordedErrors;
    }

    private static List<Path> writeCompileCheckStubs(Path root) throws Exception {
        Map<String, String> stubs = Map.of(
            "jakarta/enterprise/context/ApplicationScoped.java",
            "package jakarta.enterprise.context; public @interface ApplicationScoped {}",
            "io/quarkus/arc/Unremovable.java",
            "package io.quarkus.arc; public @interface Unremovable {}");
        List<Path> paths = new ArrayList<>();
        for (Map.Entry<String, String> entry : stubs.entrySet()) {
            Path p = root.resolve(entry.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, entry.getValue(), StandardCharsets.UTF_8);
            paths.add(p);
        }
        return paths;
    }
}
