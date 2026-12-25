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

import java.math.BigDecimal;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import com.squareup.javapoet.ClassName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.persistence.document.DocumentArraySink;
import org.pipelineframework.persistence.document.DocumentSink;
import org.pipelineframework.persistence.document.SnapshotDocumentAdapter;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Requirements-first adversarial verification suite for ADR-0105 compiler obligations
 * ({@code CMP-01}..{@code CMP-04}): generated adapter execution for all 7 {@code @SnapshotTtl}
 * types, negative placement/type matrix, class inheritance & overridden getters, and backend
 * selector conflicts.
 */
class SnapshotDocumentAdversarialTest {

    @TempDir
    Path tempDir;

    @Test
    void cmp01GeneratedAdaptersEmitExactUtcEpochSecondsAndOmitNullOrEmptyOptionalTtl() throws Exception {
        Map<String, String> sources = Map.of(
            "com/example/ttl/InstantSnap.java", """
                package com.example.ttl;
                import java.time.Instant;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public record InstantSnap(UUID id, @SnapshotTtl Instant expiresAt) {}
                """,
            "com/example/ttl/OffsetSnap.java", """
                package com.example.ttl;
                import java.time.OffsetDateTime;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public record OffsetSnap(UUID id, @SnapshotTtl OffsetDateTime expiresAt) {}
                """,
            "com/example/ttl/BoxedLongSnap.java", """
                package com.example.ttl;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public record BoxedLongSnap(UUID id, @SnapshotTtl Long expiresAt) {}
                """,
            "com/example/ttl/OptInstantSnap.java", """
                package com.example.ttl;
                import java.time.Instant;
                import java.util.Optional;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public record OptInstantSnap(UUID id, @SnapshotTtl Optional<Instant> expiresAt) {}
                """,
            "com/example/ttl/OptLongSnap.java", """
                package com.example.ttl;
                import java.util.Optional;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public record OptLongSnap(UUID id, @SnapshotTtl Optional<Long> expiresAt) {}
                """);

        CompiledAdapters compiled = compileAndLoadAdapters(sources, List.of(
            "com.example.ttl.InstantSnap",
            "com.example.ttl.OffsetSnap",
            "com.example.ttl.BoxedLongSnap",
            "com.example.ttl.OptInstantSnap",
            "com.example.ttl.OptLongSnap"));
        assertTrue(compiled.errors().isEmpty(), "Expected zero compile errors: " + compiled.errors());

        try (URLClassLoader loader = compiled.classLoader()) {
            UUID id = UUID.randomUUID();

            // 1. Instant with non-zero nanos -> exact epoch seconds (never millis!)
            Instant withNanos = Instant.ofEpochSecond(1_800_000_123L, 987_654_321);
            RecordingSink instantSink = invokeBindFields(loader, "com.example.ttl.InstantSnap",
                new Class<?>[] {UUID.class, Instant.class}, new Object[] {id, withNanos});
            assertEquals(1_800_000_123L, instantSink.ttlCalls.get("expiresAt"));
            assertFalse(instantSink.nullCalls.contains("expiresAt"));

            // 2. OffsetDateTime with +05:30 offset -> exact UTC epoch seconds
            OffsetDateTime ist = OffsetDateTime.of(2030, 1, 1, 5, 30, 0, 500_000_000, ZoneOffset.ofHoursMinutes(5, 30));
            RecordingSink offsetSink = invokeBindFields(loader, "com.example.ttl.OffsetSnap",
                new Class<?>[] {UUID.class, OffsetDateTime.class}, new Object[] {id, ist});
            assertEquals(ist.toEpochSecond(), offsetSink.ttlCalls.get("expiresAt"));

            // 3. Boxed Long null -> putTtlEpochSeconds called with null (never 0L or putNull)
            RecordingSink nullLongSink = invokeBindFields(loader, "com.example.ttl.BoxedLongSnap",
                new Class<?>[] {UUID.class, Long.class}, new Object[] {id, null});
            assertTrue(nullLongSink.ttlCalls.containsKey("expiresAt"));
            assertEquals(null, nullLongSink.ttlCalls.get("expiresAt"));
            assertFalse(nullLongSink.nullCalls.contains("expiresAt"));

            // 4. Optional<Instant> empty and null Optional reference -> no NPE, omitted completely
            RecordingSink emptyOptSink = invokeBindFields(loader, "com.example.ttl.OptInstantSnap",
                new Class<?>[] {UUID.class, Optional.class}, new Object[] {id, Optional.empty()});
            assertTrue(emptyOptSink.ttlCalls.isEmpty());
            assertTrue(emptyOptSink.nullCalls.isEmpty());

            RecordingSink nullOptRefSink = invokeBindFields(loader, "com.example.ttl.OptLongSnap",
                new Class<?>[] {UUID.class, Optional.class}, new Object[] {id, null});
            assertTrue(nullOptRefSink.ttlCalls.isEmpty());
            assertTrue(nullOptRefSink.nullCalls.isEmpty());
        }
    }

    @Test
    void cmp02RejectsIllegalSnapshotTtlTypesPlacementsAndCollisions() throws Exception {
        List<String> unsupportedTypes = List.of(
            "int", "Integer", "java.time.LocalDate", "java.time.LocalDateTime",
            "java.time.ZonedDateTime", "java.time.Duration", "java.math.BigDecimal",
            "java.util.Optional<String>", "java.util.Optional<Integer>", "java.util.List<java.time.Instant>");
        for (int i = 0; i < unsupportedTypes.size(); i++) {
            String type = unsupportedTypes.get(i);
            String name = "BadTtlType" + i;
            String src = """
                package com.example.bad;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public record %s(UUID id, @SnapshotTtl %s expiresAt) {}
                """.formatted(name, type);
            List<String> errors = validateOnly(Map.of("com/example/bad/" + name + ".java", src), "com.example.bad." + name);
            assertFalse(errors.isEmpty(), "Expected compile error for @SnapshotTtl on unsupported type " + type);
        }

        // @SnapshotTtl("id") colliding with id field name
        String idNameCollision = """
            package com.example.bad;
            import java.time.Instant;
            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotTtl;
            public record CollideIdName(UUID id, @SnapshotTtl("id") Instant expiresAt) {}
            """;
        assertTrue(validateOnly(Map.of("com/example/bad/CollideIdName.java", idNameCollision), "com.example.bad.CollideIdName")
            .stream().anyMatch(e -> e.contains("Duplicate document field name")));

        // Nested record inside List<Nested> carrying @SnapshotTtl
        Map<String, String> nestedInList = Map.of(
            "com/example/bad/ChildTtl.java", """
                package com.example.bad;
                import java.time.Instant;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public record ChildTtl(@SnapshotTtl Instant exp) {}
                """,
            "com/example/bad/ParentList.java", """
                package com.example.bad;
                import java.util.List;
                import java.util.UUID;
                public record ParentList(UUID id, List<ChildTtl> items) {}
                """);
        assertTrue(validateOnly(nestedInList, "com.example.bad.ParentList")
            .stream().anyMatch(e -> e.contains("only supported on top-level")));

        // Conflicting @SnapshotTtl names on record component vs explicit accessor
        String accessorConflict = """
            package com.example.bad;
            import java.time.Instant;
            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotTtl;
            public record AccessorConflict(UUID id, @SnapshotTtl("a") Instant expiresAt) {
                @Override
                @SnapshotTtl("b")
                public Instant expiresAt() { return expiresAt; }
            }
            """;
        assertTrue(validateOnly(Map.of("com/example/bad/AccessorConflict.java", accessorConflict), "com.example.bad.AccessorConflict")
            .stream().anyMatch(e -> e.contains("Conflicting @SnapshotTtl names")));
    }

    @Test
    void cmp03HandlesInheritedAndOverriddenSnapshotTtlGettersDeterministically() throws Exception {
        // 1. Superclass @SnapshotTtl inherited by unannotated subclass override -> VALID
        Map<String, String> unannotatedOverride = Map.of(
            "com/example/inh/BaseSnap.java", """
                package com.example.inh;
                import java.time.Instant;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public class BaseSnap {
                    private final UUID id;
                    private final Instant expiresAt;
                    public BaseSnap(UUID id, Instant expiresAt) { this.id = id; this.expiresAt = expiresAt; }
                    public UUID getId() { return id; }
                    @SnapshotTtl("ttl_sec")
                    public Instant getExpiresAt() { return expiresAt; }
                }
                """,
            "com/example/inh/SubSnap.java", """
                package com.example.inh;
                import java.time.Instant;
                import java.util.UUID;
                public class SubSnap extends BaseSnap {
                    public SubSnap(UUID id, Instant expiresAt) { super(id, expiresAt); }
                    @Override
                    public Instant getExpiresAt() { return super.getExpiresAt(); }
                }
                """);
        assertTrue(validateOnly(unannotatedOverride, "com.example.inh.SubSnap").isEmpty());

        // 2. Superclass + subclass both carry @SnapshotTtl with same name -> VALID (not unmatched/duplicate!)
        Map<String, String> matchingOverride = Map.of(
            "com/example/inh2/BaseSnap.java", """
                package com.example.inh2;
                import java.time.Instant;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public class BaseSnap {
                    private final UUID id;
                    private final Instant expiresAt;
                    public BaseSnap(UUID id, Instant expiresAt) { this.id = id; this.expiresAt = expiresAt; }
                    public UUID getId() { return id; }
                    @SnapshotTtl("ttl_sec")
                    public Instant getExpiresAt() { return expiresAt; }
                }
                """,
            "com/example/inh2/SubSnap.java", """
                package com.example.inh2;
                import java.time.Instant;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public class SubSnap extends BaseSnap {
                    public SubSnap(UUID id, Instant expiresAt) { super(id, expiresAt); }
                    @Override
                    @SnapshotTtl("ttl_sec")
                    public Instant getExpiresAt() { return super.getExpiresAt(); }
                }
                """);
        assertTrue(validateOnly(matchingOverride, "com.example.inh2.SubSnap").isEmpty());

        // 3. Superclass @SnapshotTtl("a") vs subclass override @SnapshotTtl("b") -> ERROR
        Map<String, String> conflictingOverride = Map.of(
            "com/example/inh3/BaseSnap.java", """
                package com.example.inh3;
                import java.time.Instant;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public class BaseSnap {
                    private final UUID id;
                    private final Instant expiresAt;
                    public BaseSnap(UUID id, Instant expiresAt) { this.id = id; this.expiresAt = expiresAt; }
                    public UUID getId() { return id; }
                    @SnapshotTtl("a")
                    public Instant getExpiresAt() { return expiresAt; }
                }
                """,
            "com/example/inh3/SubSnap.java", """
                package com.example.inh3;
                import java.time.Instant;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public class SubSnap extends BaseSnap {
                    public SubSnap(UUID id, Instant expiresAt) { super(id, expiresAt); }
                    @Override
                    @SnapshotTtl("b")
                    public Instant getExpiresAt() { return super.getExpiresAt(); }
                }
                """);
        assertTrue(validateOnly(conflictingOverride, "com.example.inh3.SubSnap")
            .stream().anyMatch(e -> e.contains("Conflicting @SnapshotTtl names")));

        // 4. Superclass @SnapshotTtl + subclass second @SnapshotTtl on another field -> ERROR
        Map<String, String> secondTtlInSubclass = Map.of(
            "com/example/inh4/BaseSnap.java", """
                package com.example.inh4;
                import java.time.Instant;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public class BaseSnap {
                    private final UUID id;
                    private final Instant expiresAt;
                    public BaseSnap(UUID id, Instant expiresAt) { this.id = id; this.expiresAt = expiresAt; }
                    public UUID getId() { return id; }
                    @SnapshotTtl
                    public Instant getExpiresAt() { return expiresAt; }
                }
                """,
            "com/example/inh4/SubSnap.java", """
                package com.example.inh4;
                import java.time.Instant;
                import java.util.UUID;
                import org.pipelineframework.persistence.annotation.SnapshotTtl;
                public class SubSnap extends BaseSnap {
                    private final Instant retainUntil;
                    public SubSnap(UUID id, Instant expiresAt, Instant retainUntil) {
                        super(id, expiresAt);
                        this.retainUntil = retainUntil;
                    }
                    @SnapshotTtl
                    public Instant getRetainUntil() { return retainUntil; }
                }
                """);
        assertTrue(validateOnly(secondTtlInSubclass, "com.example.inh4.SubSnap")
            .stream().anyMatch(e -> e.contains("multiple @SnapshotTtl")));
    }

    @Test
    void cmp04BackendSelectorHandlesAliasesTyposCoexistenceAndSqlConflict() {
        PipelineCompilationContext dynamoAlias = mock(PipelineCompilationContext.class);
        when(dynamoAlias.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(Map.of("persistence.backend", "dynamo")));
        assertEquals(PersistenceBackendSelector.Selection.DOCUMENT, PersistenceBackendSelector.resolve(dynamoAlias, true));

        PipelineCompilationContext typo = mock(PipelineCompilationContext.class);
        PipelineCompilerDiagnostics typoDiags = mock(PipelineCompilerDiagnostics.class);
        when(typo.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(Map.of("persistence.backend", "dynamdb")));
        when(typo.getCompilerDiagnostics()).thenReturn(typoDiags);
        assertEquals(PersistenceBackendSelector.Selection.NONE, PersistenceBackendSelector.resolve(typo, true));
        verify(typoDiags).error(org.mockito.ArgumentMatchers.contains("Unknown -Apersistence.backend"));

        // DynamoDB + MongoDB both on classpath -> cleanly selects DOCUMENT (shared SnapshotDocumentAdapter)
        PipelineCompilationContext mongoAndDynamo = mock(PipelineCompilationContext.class);
        ProcessingEnvironment envBothDocs = mock(ProcessingEnvironment.class);
        Elements elemsBothDocs = mock(Elements.class);
        when(mongoAndDynamo.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(Map.of()));
        when(mongoAndDynamo.getProcessingEnv()).thenReturn(envBothDocs);
        when(envBothDocs.getElementUtils()).thenReturn(elemsBothDocs);
        when(elemsBothDocs.getTypeElement(PersistenceBackendSelector.MONGO_PROVIDER_FQCN)).thenReturn(mock(TypeElement.class));
        when(elemsBothDocs.getTypeElement(PersistenceBackendSelector.DYNAMODB_PROVIDER_FQCN)).thenReturn(mock(TypeElement.class));
        assertEquals(PersistenceBackendSelector.Selection.DOCUMENT, PersistenceBackendSelector.resolve(mongoAndDynamo, true));

        // DynamoDB + SQL both on classpath without explicit selector -> explicit diagnostic + NONE
        PipelineCompilationContext sqlAndDynamo = mock(PipelineCompilationContext.class);
        ProcessingEnvironment envConflict = mock(ProcessingEnvironment.class);
        Elements elemsConflict = mock(Elements.class);
        PipelineCompilerDiagnostics conflictDiags = mock(PipelineCompilerDiagnostics.class);
        when(sqlAndDynamo.getCompilerOptions()).thenReturn(new PipelineCompilerOptions(Map.of()));
        when(sqlAndDynamo.getProcessingEnv()).thenReturn(envConflict);
        when(envConflict.getElementUtils()).thenReturn(elemsConflict);
        when(sqlAndDynamo.getCompilerDiagnostics()).thenReturn(conflictDiags);
        when(elemsConflict.getTypeElement(PersistenceBackendSelector.DYNAMODB_PROVIDER_FQCN)).thenReturn(mock(TypeElement.class));
        when(elemsConflict.getTypeElement(PersistenceBackendSelector.REACTIVE_SQL_PROVIDER_FQCN)).thenReturn(mock(TypeElement.class));
        assertEquals(PersistenceBackendSelector.Selection.NONE, PersistenceBackendSelector.resolve(sqlAndDynamo, true));
        verify(conflictDiags).error(org.mockito.ArgumentMatchers.contains("Both SQL and document"));
    }

    @SuppressWarnings("unchecked")
    private static RecordingSink invokeBindFields(
        URLClassLoader loader,
        String recordFqcn,
        Class<?>[] ctorParamTypes,
        Object[] ctorArgs
    ) throws Exception {
        Class<?> recordClass = loader.loadClass(recordFqcn);
        Object instance = recordClass.getDeclaredConstructor(ctorParamTypes).newInstance(ctorArgs);
        Class<?> adapterClass = loader.loadClass(recordFqcn + "SnapshotDocumentAdapter");
        SnapshotDocumentAdapter<Object> adapter =
            (SnapshotDocumentAdapter<Object>) adapterClass.getDeclaredConstructor().newInstance();
        RecordingSink sink = new RecordingSink();
        adapter.bindFields(instance, sink);
        return sink;
    }

    private record CompiledAdapters(List<String> errors, URLClassLoader classLoader) {
    }

    private CompiledAdapters compileAndLoadAdapters(Map<String, String> sources, List<String> targets) throws Exception {
        Path srcRoot = Files.createTempDirectory(tempDir, "adv-src-");
        Path classesRoot = Files.createTempDirectory(tempDir, "adv-cls-");
        Path outDir = Files.createTempDirectory(tempDir, "adv-gen-");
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
            JavaCompiler.CompilationTask task = compiler.getTask(
                null, fm, null, List.of("-d", classesRoot.toString(), "-classpath", System.getProperty("java.class.path")),
                null, units);
            task.setProcessors(List.of(new AbstractProcessor() {
                private boolean ran;
                @Override public Set<String> getSupportedAnnotationTypes() { return Set.of("*"); }
                @Override public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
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
                        "persistence", AspectScope.GLOBAL, AspectPosition.AFTER_STEP, 0,
                        Map.of("pluginImplementationClass", "org.pipelineframework.plugin.persistence.PersistenceService"),
                        targets);
                    when(ctx.getAspectModels()).thenReturn(List.of(aspect));
                    new SnapshotDocumentValidator().validate(ctx);
                    if (recordedErrors.isEmpty()) {
                        SnapshotDocumentAdapterGenerator gen = new SnapshotDocumentAdapterGenerator();
                        for (String fqcn : targets) {
                            gen.generateIfSupported(ctx, ClassName.bestGuess(fqcn),
                                ClassName.bestGuess(fqcn).packageName(), DeploymentRole.PLUGIN_SERVER, outDir);
                        }
                    }
                    return false;
                }
            }));
            assertTrue(task.call());
            Path genClasses = Files.createTempDirectory(tempDir, "adv-gen-cls-");
            if (recordedErrors.isEmpty()) {
                List<Path> genSources;
                try (var stream = Files.walk(outDir)) {
                    genSources = stream.filter(p -> p.toString().endsWith(".java")).toList();
                }
                Path stubRoot = Files.createTempDirectory(tempDir, "adv-stub-");
                Map<String, String> stubs = Map.of(
                    "jakarta/enterprise/context/ApplicationScoped.java",
                    "package jakarta.enterprise.context; public @interface ApplicationScoped {}",
                    "io/quarkus/arc/Unremovable.java",
                    "package io.quarkus.arc; public @interface Unremovable {}");
                List<Path> all = new ArrayList<>(genSources);
                for (var e : stubs.entrySet()) {
                    Path p = stubRoot.resolve(e.getKey());
                    Files.createDirectories(p.getParent());
                    Files.writeString(p, e.getValue(), StandardCharsets.UTF_8);
                    all.add(p);
                }
                DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
                Boolean ok = compiler.getTask(null, fm, diags,
                    List.of("-d", genClasses.toString(),
                        "-classpath", classesRoot + java.io.File.pathSeparator + System.getProperty("java.class.path")),
                    null, fm.getJavaFileObjectsFromPaths(all)).call();
                assertTrue(Boolean.TRUE.equals(ok), "Generated adapter compile failed: " + diags.getDiagnostics());
            }
            URLClassLoader loader = new URLClassLoader(
                new URL[] {classesRoot.toUri().toURL(), genClasses.toUri().toURL()},
                getClass().getClassLoader());
            return new CompiledAdapters(recordedErrors, loader);
        }
    }

    private List<String> validateOnly(Map<String, String> sources, String targetFqcn) throws Exception {
        CompiledAdapters res = compileAndLoadAdapters(sources, List.of(targetFqcn));
        res.classLoader().close();
        return res.errors();
    }

    private static final class RecordingSink implements DocumentSink {
        final Map<String, Long> ttlCalls = new LinkedHashMap<>();
        final List<String> nullCalls = new ArrayList<>();

        @Override public void putNull(String name) { nullCalls.add(name); }
        @Override public void putString(String name, String value) {}
        @Override public void putBoolean(String name, Boolean value) {}
        @Override public void putInt(String name, Integer value) {}
        @Override public void putLong(String name, Long value) {}
        @Override public void putDouble(String name, Double value) {}
        @Override public void putDecimal(String name, BigDecimal value) {}
        @Override public void putInstant(String name, Instant value) {}
        @Override public void putLocalDate(String name, java.time.LocalDate value) {}
        @Override public void putLocalDateTime(String name, java.time.LocalDateTime value) {}
        @Override public void putOffsetDateTime(String name, OffsetDateTime value) {}
        @Override public void putUuid(String name, UUID value) {}
        @Override public void putBytes(String name, byte[] value) {}
        @Override public void putDocument(String name, Consumer<DocumentSink> writer) {}
        @Override public void putArray(String name, Consumer<DocumentArraySink> writer) {}
        @Override public void putValue(String name, Object value) {}
        @Override public void putTtlEpochSeconds(String name, Long epochSeconds) { ttlCalls.put(name, epochSeconds); }
    }
}
