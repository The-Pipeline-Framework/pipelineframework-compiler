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

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import javax.annotation.processing.Filer;
import javax.annotation.processing.FilerException;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.tools.FileObject;
import javax.tools.StandardLocation;

import com.squareup.javapoet.AnnotationSpec;
import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.CodeBlock;
import com.squareup.javapoet.FieldSpec;
import com.squareup.javapoet.JavaFile;
import com.squareup.javapoet.MethodSpec;
import com.squareup.javapoet.ParameterizedTypeName;
import com.squareup.javapoet.TypeSpec;
import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.ir.DeploymentRole;

/**
 * Emits reflection-free {@code SnapshotSqlAdapter<T>} CDI beans and deterministic PostgreSQL DDL
 * files ({@code META-INF/pipeline/sql/<table_name>.sql}) for persisted TPF snapshot types (ADR-0100).
 */
final class SnapshotSqlAdapterGenerator {

    private static final String SQL_PKG = "org.pipelineframework.persistence.sql";
    private static final ClassName SNAPSHOT_SQL_ADAPTER = ClassName.get(SQL_PKG, "SnapshotSqlAdapter");
    private static final ClassName SQL_TABLE_SPEC = ClassName.get(SQL_PKG, "SqlTableSpec");
    private static final ClassName SQL_COLUMN_SPEC = ClassName.get(SQL_PKG, "SqlColumnSpec");
    private static final ClassName SQL_COLUMN_TYPE = ClassName.get(SQL_PKG, "SqlColumnType");
    private static final ClassName SQL_PARAMETER_SINK = ClassName.get(SQL_PKG, "SqlParameterSink");
    private static final ClassName BUILT_IN_CODECS = ClassName.get(SQL_PKG, "BuiltInColumnCodecs");

    private final SnapshotSqlModelResolver modelResolver = new SnapshotSqlModelResolver();
    private final Map<String, String> emittedAdapters = new HashMap<>();
    private final Map<String, EmittedTableDdl> emittedDdls = new HashMap<>();

    private record EmittedTableDdl(String targetFqcn, String ddl) {
    }

    void generateIfSupported(
        PipelineCompilationContext ctx,
        ClassName targetClassName,
        String targetPackage,
        DeploymentRole role,
        Path outputDir
    ) {
        if (ctx == null || ctx.getProcessingEnv() == null || ctx.getProcessingEnv().getElementUtils() == null
            || targetClassName == null || outputDir == null) {
            return;
        }
        TypeElement targetElement =
            ctx.getProcessingEnv().getElementUtils().getTypeElement(targetClassName.canonicalName());
        if (targetElement == null || targetElement.getKind() == null) {
            return;
        }
        SnapshotSqlModelResolver.ResolutionResult resolution = modelResolver.resolve(targetElement);
        if (!resolution.isValid() || resolution.table().isEmpty()) {
            return;
        }
        SnapshotSqlModelResolver.ResolvedTable table = resolution.table().get();
        writeAdapterClass(ctx, targetClassName, targetPackage, role, outputDir, table);
        writeDdlResource(ctx, outputDir, table);
    }

    private void writeAdapterClass(
        PipelineCompilationContext ctx,
        ClassName targetClassName,
        String packageName,
        DeploymentRole role,
        Path outputDir,
        SnapshotSqlModelResolver.ResolvedTable table
    ) {
        String baseSimpleName = targetClassName.simpleName() + "SnapshotSqlAdapter";
        String baseFqcn = packageName.isEmpty() ? baseSimpleName : packageName + "." + baseSimpleName;
        String targetFqcn = targetClassName.canonicalName();
        String existingTarget = emittedAdapters.get(baseFqcn);
        String adapterSimpleName = baseSimpleName;
        if (existingTarget != null) {
            if (existingTarget.equals(targetFqcn)) {
                return;
            }
            adapterSimpleName = targetClassName.simpleName() + "_" + shortHash(targetFqcn) + "SnapshotSqlAdapter";
        }
        String adapterFqcn = packageName.isEmpty() ? adapterSimpleName : packageName + "." + adapterSimpleName;
        if (targetFqcn.equals(emittedAdapters.putIfAbsent(adapterFqcn, targetFqcn))) {
            return;
        }
        TypeSpec.Builder builder = TypeSpec.classBuilder(adapterSimpleName)
            .addModifiers(Modifier.PUBLIC, Modifier.FINAL)
            .addSuperinterface(ParameterizedTypeName.get(SNAPSHOT_SQL_ADAPTER, targetClassName))
            .addAnnotation(AnnotationSpec.builder(ClassName.get("jakarta.enterprise.context", "ApplicationScoped")).build())
            .addAnnotation(AnnotationSpec.builder(ClassName.get("io.quarkus.arc", "Unremovable")).build())
            .addAnnotation(AnnotationSpec.builder(ClassName.get("org.pipelineframework.annotation", "GeneratedRole"))
                .addMember("value", "$T.$L",
                    ClassName.get("org.pipelineframework.annotation", "GeneratedRole", "Role"),
                    role.name())
                .build());

        // Static immutable SqlTableSpec
        CodeBlock.Builder colsInit = CodeBlock.builder().add("$T.of(\n", List.class);
        List<SnapshotSqlModelResolver.ResolvedColumn> columns = table.columns();
        for (int i = 0; i < columns.size(); i++) {
            SnapshotSqlModelResolver.ResolvedColumn col = columns.get(i);
            colsInit.add("    new $T($S, $T.$L, $L, $L, $L)$L\n",
                SQL_COLUMN_SPEC,
                col.columnName(),
                SQL_COLUMN_TYPE,
                col.sqlTypeName(),
                col.primaryKey(),
                col.nullable(),
                col.length(),
                i + 1 < columns.size() ? "," : "");
        }
        colsInit.add(")");

        builder.addField(FieldSpec.builder(SQL_TABLE_SPEC, "TABLE_SPEC",
                Modifier.PRIVATE, Modifier.STATIC, Modifier.FINAL)
            .initializer("new $T($S, $L)", SQL_TABLE_SPEC, table.tableName(), colsInit.build())
            .build());

        // Custom ColumnCodec fields (deduplicated per codec FQCN)
        Map<String, String> codecFieldNames = new LinkedHashMap<>();
        int codecIndex = 0;
        for (SnapshotSqlModelResolver.ResolvedColumn col : columns) {
            if (col.codecClassName().isPresent() && !codecFieldNames.containsKey(col.codecClassName().get())) {
                String fieldName = "codec" + (++codecIndex);
                String codecFqcn = col.codecClassName().get();
                ClassName codecClass = ClassName.bestGuess(codecFqcn);
                builder.addField(FieldSpec.builder(codecClass, fieldName, Modifier.PRIVATE, Modifier.FINAL)
                    .initializer("new $T()", codecClass)
                    .build());
                codecFieldNames.put(codecFqcn, fieldName);
            }
        }

        // Public no-arg constructor for CDI
        builder.addMethod(MethodSpec.constructorBuilder().addModifiers(Modifier.PUBLIC).build());

        // type()
        builder.addMethod(MethodSpec.methodBuilder("type")
            .addAnnotation(Override.class)
            .addModifiers(Modifier.PUBLIC)
            .returns(ParameterizedTypeName.get(ClassName.get(Class.class), targetClassName))
            .addStatement("return $T.class", targetClassName)
            .build());

        // tableSpec()
        builder.addMethod(MethodSpec.methodBuilder("tableSpec")
            .addAnnotation(Override.class)
            .addModifiers(Modifier.PUBLIC)
            .returns(SQL_TABLE_SPEC)
            .addStatement("return TABLE_SPEC")
            .build());

        // bind(T value, SqlParameterSink sink)
        MethodSpec.Builder bind = MethodSpec.methodBuilder("bind")
            .addAnnotation(Override.class)
            .addModifiers(Modifier.PUBLIC)
            .addParameter(targetClassName, "value")
            .addParameter(SQL_PARAMETER_SINK, "sink")
            .addStatement("$T.requireNonNull(value, $S)", Objects.class, "value must not be null")
            .addStatement("$T.requireNonNull(sink, $S)", Objects.class, "sink must not be null");

        for (SnapshotSqlModelResolver.ResolvedColumn col : columns) {
            String expr = "value." + col.accessorExpression();
            switch (col.bindingKind()) {
                case DIRECT -> {
                    if (col.primitive()) {
                        bind.addStatement("sink.addValue($L, $T.$L)", expr, SQL_COLUMN_TYPE, col.sqlTypeName());
                    } else {
                        bind.addStatement("sink.addNullable($L, $T.$L)", expr, SQL_COLUMN_TYPE, col.sqlTypeName());
                    }
                }
                case CURRENCY -> bind.addStatement(
                    "$T.bindCurrency(sink, $L, $T.$L)", BUILT_IN_CODECS, expr, SQL_COLUMN_TYPE, col.sqlTypeName());
                case PATH -> bind.addStatement(
                    "$T.bindPath(sink, $L, $T.$L)", BUILT_IN_CODECS, expr, SQL_COLUMN_TYPE, col.sqlTypeName());
                case ENUM -> bind.addStatement(
                    "$T.bindEnum(sink, $L, $T.$L)", BUILT_IN_CODECS, expr, SQL_COLUMN_TYPE, col.sqlTypeName());
                case INSTANT -> bind.addStatement(
                    "$T.bindInstant(sink, $L, $T.$L)", BUILT_IN_CODECS, expr, SQL_COLUMN_TYPE, col.sqlTypeName());
                case CUSTOM_CODEC -> {
                    String fieldName = codecFieldNames.get(col.codecClassName().orElseThrow());
                    bind.addStatement("$T.bindWithCodec(sink, $L, $L)", BUILT_IN_CODECS, fieldName, expr);
                }
            }
        }
        builder.addMethod(bind.build());

        try {
            JavaFile.builder(packageName, builder.build())
                .build()
                .writeTo(outputDir);
        } catch (IOException e) {
            ctx.getCompilerDiagnostics().error(
                "Failed to generate SnapshotSqlAdapter for '" + targetClassName.canonicalName()
                    + "': " + e.getMessage());
        }
    }

    private void writeDdlResource(
        PipelineCompilationContext ctx,
        Path outputDir,
        SnapshotSqlModelResolver.ResolvedTable table
    ) {
        String ddl = renderPostgresDdl(table) + "\n";
        String targetFqcn = table.targetType().getQualifiedName().toString();
        EmittedTableDdl previous = emittedDdls.get(table.tableName());
        if (previous != null) {
            if (previous.ddl().equals(ddl)) {
                return;
            }
            ctx.getCompilerDiagnostics().error(
                "Conflicting SQL snapshot table definition for '" + table.tableName()
                    + "' between '" + previous.targetFqcn() + "' and '" + targetFqcn + "'.");
            return;
        }
        emittedDdls.put(table.tableName(), new EmittedTableDdl(targetFqcn, ddl));
        String relativePath = "META-INF/pipeline/sql/" + table.tableName() + ".sql";
        Path fileInOutput = outputDir.resolve(relativePath);
        try {
            if (fileInOutput.getParent() != null) {
                Files.createDirectories(fileInOutput.getParent());
            }
            Files.writeString(fileInOutput, ddl, StandardCharsets.UTF_8);
        } catch (IOException e) {
            ctx.getCompilerDiagnostics().error(
                "Failed to write SQL DDL resource '" + relativePath + "': " + e.getMessage());
        }

        Filer filer = ctx.getProcessingEnv().getFiler();
        if (filer != null) {
            try {
                FileObject resource = filer.createResource(StandardLocation.CLASS_OUTPUT, "", relativePath);
                try (Writer writer = resource.openWriter()) {
                    writer.write(ddl);
                }
            } catch (FilerException ignored) {
                // Already created in this compilation round (for example multiple steps persisting the same type).
            } catch (IOException e) {
                ctx.getCompilerDiagnostics().warning(
                    "Unable to mirror SQL DDL resource '" + relativePath + "' to CLASS_OUTPUT: " + e.getMessage());
            }
        }
    }

    static String renderPostgresDdl(SnapshotSqlModelResolver.ResolvedTable table) {
        String cols = table.columns().stream()
            .map(col -> "    \"" + col.columnName() + "\" " + postgresType(col)
                + (col.nullable() ? "" : " NOT NULL"))
            .collect(Collectors.joining(",\n"));
        String pks = table.columns().stream()
            .filter(SnapshotSqlModelResolver.ResolvedColumn::primaryKey)
            .map(col -> "\"" + col.columnName() + "\"")
            .collect(Collectors.joining(", "));
        return "CREATE TABLE IF NOT EXISTS \"" + table.tableName() + "\" (\n"
            + cols + ",\n"
            + "    PRIMARY KEY (" + pks + ")\n"
            + ");";
    }

    private static String postgresType(SnapshotSqlModelResolver.ResolvedColumn col) {
        return switch (col.sqlTypeName()) {
            case "UUID" -> "UUID";
            case "VARCHAR" -> col.length() > 0 ? "VARCHAR(" + col.length() + ")" : "TEXT";
            case "TEXT" -> "TEXT";
            case "BOOLEAN" -> "BOOLEAN";
            case "SMALLINT" -> "SMALLINT";
            case "INTEGER" -> "INTEGER";
            case "BIGINT" -> "BIGINT";
            case "DOUBLE" -> "DOUBLE PRECISION";
            case "DECIMAL" -> "NUMERIC";
            case "TIMESTAMP_TZ" -> "TIMESTAMPTZ";
            case "TIMESTAMP" -> "TIMESTAMP";
            case "DATE" -> "DATE";
            case "BYTEA" -> "BYTEA";
            case "JSONB" -> "JSONB";
            default -> "TEXT";
        };
    }

    private static String shortHash(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
