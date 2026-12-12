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
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import com.squareup.javapoet.ClassName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.PipelineCompilerDiagnostics;
import org.pipelineframework.processor.ir.AspectPosition;
import org.pipelineframework.processor.ir.AspectScope;
import org.pipelineframework.processor.ir.DeploymentRole;
import org.pipelineframework.processor.ir.PipelineAspectModel;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SnapshotSqlGeneratorAndValidatorTest {

    @TempDir
    Path tempDir;

    @Test
    void validatesAndGeneratesAdapterAndDdlForPureImmutableRecord() throws Exception {
        String source = """
            package com.example.snap;

            import java.math.BigDecimal;
            import java.nio.file.Path;
            import java.time.Instant;
            import java.util.Currency;
            import java.util.UUID;

            public record PaymentRecord(
                UUID id,
                String csvId,
                BigDecimal amount,
                Currency currency,
                Path inputFile,
                Instant createdAt,
                Status status
            ) {
                public enum Status { PENDING, SETTLED }
            }
            """;

        Path outDir = tempDir.resolve("gen-valid");
        List<String> errors = runWithJavac(
            Map.of("com/example/snap/PaymentRecord.java", source),
            "com.example.snap.PaymentRecord",
            outDir);

        assertTrue(errors.isEmpty(), "Expected zero validation errors, got: " + errors);

        Path adapterFile = outDir.resolve("com/example/snap/PaymentRecordSnapshotSqlAdapter.java");
        assertTrue(Files.exists(adapterFile), "Expected generated SnapshotSqlAdapter");
        String adapter = Files.readString(adapterFile, StandardCharsets.UTF_8);
        assertTrue(adapter.contains("implements SnapshotSqlAdapter<PaymentRecord>"));
        assertTrue(adapter.contains("new SqlTableSpec(\"payment_record\""));
        assertTrue(adapter.contains("new SqlColumnSpec(\"id\", SqlColumnType.UUID, true, false, 0)"));
        assertTrue(adapter.contains("new SqlColumnSpec(\"csv_id\", SqlColumnType.VARCHAR, false, true, 0)"));
        assertTrue(adapter.contains("BuiltInColumnCodecs.bindCurrency(sink, value.currency(), SqlColumnType.VARCHAR)"));
        assertTrue(adapter.contains("BuiltInColumnCodecs.bindPath(sink, value.inputFile(), SqlColumnType.VARCHAR)"));
        assertTrue(adapter.contains("BuiltInColumnCodecs.bindInstant(sink, value.createdAt(), SqlColumnType.TIMESTAMP_TZ)"));
        assertTrue(adapter.contains("BuiltInColumnCodecs.bindEnum(sink, value.status(), SqlColumnType.VARCHAR)"));

        Path ddlFile = outDir.resolve("META-INF/pipeline/sql/payment_record.sql");
        assertTrue(Files.exists(ddlFile), "Expected generated DDL file");
        String ddl = Files.readString(ddlFile, StandardCharsets.UTF_8);
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS \"payment_record\""));
        assertTrue(ddl.contains("\"id\" UUID NOT NULL"));
        assertTrue(ddl.contains("\"csv_id\" TEXT"));
        assertTrue(ddl.contains("\"amount\" NUMERIC"));
        assertFalse(ddl.contains("NUMERIC(38, 6)"));
        assertTrue(ddl.contains("PRIMARY KEY (\"id\")"));
    }

    @Test
    void supportsSnapshotAnnotationsCompositeKeyAndJsonColumn() throws Exception {
        String source = """
            package com.example.snap;

            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotColumn;
            import org.pipelineframework.persistence.annotation.SnapshotId;
            import org.pipelineframework.persistence.annotation.SnapshotTable;

            @SnapshotTable("ledger_entries")
            public record LedgerEntry(
                @SnapshotId String tenantId,
                @SnapshotId UUID entryId,
                @SnapshotColumn(value = "payload_json", nullable = false, json = true) String payload,
                @SnapshotColumn(length = 32, nullable = false) String code
            ) {}
            """;

        Path outDir = tempDir.resolve("gen-annotated");
        List<String> errors = runWithJavac(
            Map.of("com/example/snap/LedgerEntry.java", source),
            "com.example.snap.LedgerEntry",
            outDir);

        assertTrue(errors.isEmpty(), "Expected zero validation errors, got: " + errors);

        String ddl = Files.readString(outDir.resolve("META-INF/pipeline/sql/ledger_entries.sql"), StandardCharsets.UTF_8);
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS \"ledger_entries\""));
        assertTrue(ddl.contains("\"payload_json\" JSONB NOT NULL"));
        assertTrue(ddl.contains("\"code\" VARCHAR(32) NOT NULL"));
        assertTrue(ddl.contains("PRIMARY KEY (\"tenant_id\", \"entry_id\")"));
    }

    @Test
    void rejectsRecordMissingPrimaryKey() throws Exception {
        String source = """
            package com.example.snap;

            public record NoKeyRecord(String name, int count) {}
            """;

        List<String> errors = runWithJavac(
            Map.of("com/example/snap/NoKeyRecord.java", source),
            "com.example.snap.NoKeyRecord",
            tempDir.resolve("gen-nokey"));

        assertFalse(errors.isEmpty());
        assertTrue(errors.stream().anyMatch(msg -> msg.contains("must declare a primary key")));
    }

    @Test
    void rejectsUnsupportedColumnTypeWithoutCodec() throws Exception {
        String source = """
            package com.example.snap;

            import java.util.List;
            import java.util.UUID;

            public record NestedListRecord(UUID id, List<String> tags) {}
            """;

        List<String> errors = runWithJavac(
            Map.of("com/example/snap/NestedListRecord.java", source),
            "com.example.snap.NestedListRecord",
            tempDir.resolve("gen-unsupported"));

        assertFalse(errors.isEmpty());
        assertTrue(errors.stream().anyMatch(msg -> msg.contains("Unsupported persisted snapshot column type")));
    }

    @Test
    void rejectsDuplicateColumnNames() throws Exception {
        String source = """
            package com.example.snap;

            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotColumn;

            public record DupColRecord(
                UUID id,
                @SnapshotColumn("same_col") String first,
                @SnapshotColumn("SAME_COL") String second
            ) {}
            """;

        List<String> errors = runWithJavac(
            Map.of("com/example/snap/DupColRecord.java", source),
            "com.example.snap.DupColRecord",
            tempDir.resolve("gen-dupcol"));

        assertFalse(errors.isEmpty());
        assertTrue(errors.stream().anyMatch(msg -> msg.contains("Duplicate SQL column name")));
    }

    @Test
    void rejectsIdentifiersExceedingPostgresLimit() throws Exception {
        String longName = "a".repeat(64);
        String source = """
            package com.example.snap;

            import java.util.UUID;
            import org.pipelineframework.persistence.annotation.SnapshotColumn;

            public record LongColRecord(
                UUID id,
                @SnapshotColumn("%s") String payload
            ) {}
            """.formatted(longName);

        List<String> errors = runWithJavac(
            Map.of("com/example/snap/LongColRecord.java", source),
            "com.example.snap.LongColRecord",
            tempDir.resolve("gen-longcol"));

        assertFalse(errors.isEmpty());
        assertTrue(errors.stream().anyMatch(msg -> msg.contains("63-byte limit")));
    }

    @Test
    void skipsCheckedExceptionAndIncompatibleGettersOnSnapshotClass() throws Exception {
        String source = """
            package com.example.snap;

            import java.io.IOException;
            import java.util.UUID;

            public class BadGetterSnapshot {
                private UUID id;
                private Status status;
                public enum Status { OK }

                public UUID getId() throws IOException {
                    return id;
                }

                public String getStatus() {
                    return status == null ? null : status.name();
                }
            }
            """;

        List<String> errors = runWithJavac(
            Map.of("com/example/snap/BadGetterSnapshot.java", source),
            "com.example.snap.BadGetterSnapshot",
            tempDir.resolve("gen-badgetter"));

        assertFalse(errors.isEmpty());
        assertTrue(errors.stream().anyMatch(msg -> msg.contains("has no readable record components or getter-backed properties")));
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

                    new SnapshotSqlValidator().validate(ctx);
                    if (recordedErrors.isEmpty()) {
                        new SnapshotSqlAdapterGenerator().generateIfSupported(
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
                    generatedSources = stream
                        .filter(path -> path.toString().endsWith(".java"))
                        .toList();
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
                    javax.tools.DiagnosticCollector<JavaFileObject> genDiags = new javax.tools.DiagnosticCollector<>();
                    Boolean compiled = compiler.getTask(null, fm, genDiags, genOptions, null, genUnits).call();
                    assertTrue(Boolean.TRUE.equals(compiled),
                        "Expected generated SnapshotSqlAdapter to compile cleanly, diagnostics: " + genDiags.getDiagnostics());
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
            "package io.quarkus.arc; public @interface Unremovable {}",
            "org/pipelineframework/persistence/sql/SqlColumnType.java",
            "package org.pipelineframework.persistence.sql; public enum SqlColumnType { UUID, VARCHAR, TEXT, BOOLEAN, SMALLINT, INTEGER, BIGINT, DOUBLE, DECIMAL, TIMESTAMP_TZ, TIMESTAMP, DATE, BYTEA, JSONB }",
            "org/pipelineframework/persistence/sql/SqlColumnSpec.java",
            "package org.pipelineframework.persistence.sql; public record SqlColumnSpec(String columnName, SqlColumnType sqlType, boolean primaryKey, boolean nullable, int length) {}",
            "org/pipelineframework/persistence/sql/SqlTableSpec.java",
            "package org.pipelineframework.persistence.sql; import java.util.List; public record SqlTableSpec(String tableName, List<SqlColumnSpec> columns) {}",
            "org/pipelineframework/persistence/sql/SqlParameterSink.java",
            "package org.pipelineframework.persistence.sql; public interface SqlParameterSink { void addValue(Object v, SqlColumnType t); void addNull(SqlColumnType t); default void addNullable(Object v, SqlColumnType t) { if (v == null) addNull(t); else addValue(v, t); } }",
            "org/pipelineframework/persistence/sql/SnapshotSqlAdapter.java",
            "package org.pipelineframework.persistence.sql; public interface SnapshotSqlAdapter<T> { Class<T> type(); SqlTableSpec tableSpec(); void bind(T value, SqlParameterSink sink); }",
            "org/pipelineframework/persistence/sql/BuiltInColumnCodecs.java",
            "package org.pipelineframework.persistence.sql; import java.nio.file.Path; import java.time.Instant; import java.util.Currency; public final class BuiltInColumnCodecs { public static void bindCurrency(SqlParameterSink s, Currency v, SqlColumnType t) {} public static void bindPath(SqlParameterSink s, Path v, SqlColumnType t) {} public static void bindEnum(SqlParameterSink s, Enum<?> v, SqlColumnType t) {} public static void bindInstant(SqlParameterSink s, Instant v, SqlColumnType t) {} }");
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
