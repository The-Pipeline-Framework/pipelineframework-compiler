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
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;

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
import org.pipelineframework.processor.phase.SnapshotDocumentModelResolver.CollectionShape;
import org.pipelineframework.processor.phase.SnapshotDocumentModelResolver.CustomCodecShape;
import org.pipelineframework.processor.phase.SnapshotDocumentModelResolver.MapShape;
import org.pipelineframework.processor.phase.SnapshotDocumentModelResolver.NestedObjectShape;
import org.pipelineframework.processor.phase.SnapshotDocumentModelResolver.OptionalShape;
import org.pipelineframework.processor.phase.SnapshotDocumentModelResolver.ResolvedDocument;
import org.pipelineframework.processor.phase.SnapshotDocumentModelResolver.ResolvedField;
import org.pipelineframework.processor.phase.SnapshotDocumentModelResolver.ScalarShape;
import org.pipelineframework.processor.phase.SnapshotDocumentModelResolver.SealedUnionShape;
import org.pipelineframework.processor.phase.SnapshotDocumentModelResolver.UnionVariant;
import org.pipelineframework.processor.phase.SnapshotDocumentModelResolver.ValueShape;

/**
 * Emits zero-reflection {@code SnapshotDocumentAdapter<T>} CDI beans for persisted TPF snapshot
 * types targeting document stores such as MongoDB (ADR-0104).
 */
final class SnapshotDocumentAdapterGenerator {

    private static final String DOC_PKG = "org.pipelineframework.persistence.document";
    private static final ClassName SNAPSHOT_DOCUMENT_ADAPTER = ClassName.get(DOC_PKG, "SnapshotDocumentAdapter");
    private static final ClassName DOCUMENT_COLLECTION_SPEC = ClassName.get(DOC_PKG, "DocumentCollectionSpec");
    private static final ClassName DOCUMENT_FIELD_SPEC = ClassName.get(DOC_PKG, "DocumentFieldSpec");
    private static final ClassName DOCUMENT_SINK = ClassName.get(DOC_PKG, "DocumentSink");
    private static final ClassName BUILT_IN_CODECS = ClassName.get(DOC_PKG, "BuiltInDocumentCodecs");

    private final SnapshotDocumentModelResolver modelResolver = new SnapshotDocumentModelResolver();
    private final Map<String, String> emittedAdapters = new HashMap<>();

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
        SnapshotDocumentModelResolver.ResolutionResult resolution = modelResolver.resolve(targetElement);
        if (!resolution.isValid() || resolution.document().isEmpty()) {
            return;
        }
        writeAdapterClass(ctx, targetClassName, targetPackage, role, outputDir, resolution.document().get());
    }

    private void writeAdapterClass(
        PipelineCompilationContext ctx,
        ClassName targetClassName,
        String packageName,
        DeploymentRole role,
        Path outputDir,
        ResolvedDocument doc
    ) {
        String baseSimpleName = targetClassName.simpleName() + "SnapshotDocumentAdapter";
        String baseFqcn = packageName.isEmpty() ? baseSimpleName : packageName + "." + baseSimpleName;
        String targetFqcn = targetClassName.canonicalName();
        String existingTarget = emittedAdapters.get(baseFqcn);
        String adapterSimpleName = baseSimpleName;
        if (existingTarget != null) {
            if (existingTarget.equals(targetFqcn)) {
                return;
            }
            adapterSimpleName = targetClassName.simpleName() + "_" + shortHash(targetFqcn) + "SnapshotDocumentAdapter";
        }
        String adapterFqcn = packageName.isEmpty() ? adapterSimpleName : packageName + "." + adapterSimpleName;
        if (targetFqcn.equals(emittedAdapters.putIfAbsent(adapterFqcn, targetFqcn))) {
            return;
        }

        TypeSpec.Builder builder = TypeSpec.classBuilder(adapterSimpleName)
            .addModifiers(Modifier.PUBLIC, Modifier.FINAL)
            .addSuperinterface(ParameterizedTypeName.get(SNAPSHOT_DOCUMENT_ADAPTER, targetClassName))
            .addAnnotation(AnnotationSpec.builder(ClassName.get("jakarta.enterprise.context", "ApplicationScoped")).build())
            .addAnnotation(AnnotationSpec.builder(ClassName.get("io.quarkus.arc", "Unremovable")).build())
            .addAnnotation(AnnotationSpec.builder(ClassName.get("org.pipelineframework.annotation", "GeneratedRole"))
                .addMember("value", "$T.$L",
                    ClassName.get("org.pipelineframework.annotation", "GeneratedRole", "Role"),
                    role.name())
                .build());

        // Static immutable DocumentCollectionSpec
        CodeBlock.Builder idsInit = CodeBlock.builder().add("$T.of(", List.class);
        for (int i = 0; i < doc.idFields().size(); i++) {
            idsInit.add("$S$L", doc.idFields().get(i).fieldName(), i + 1 < doc.idFields().size() ? ", " : "");
        }
        idsInit.add(")");

        CodeBlock.Builder fieldsInit = CodeBlock.builder().add("$T.of(\n", List.class);
        List<ResolvedField> allFields = doc.allFields();
        for (int i = 0; i < allFields.size(); i++) {
            ResolvedField f = allFields.get(i);
            fieldsInit.add("    new $T($S, $L, $L)$L\n",
                DOCUMENT_FIELD_SPEC,
                f.fieldName(),
                f.idField(),
                f.nullable(),
                i + 1 < allFields.size() ? "," : "");
        }
        fieldsInit.add(")");

        FieldSpec.Builder specField = FieldSpec.builder(DOCUMENT_COLLECTION_SPEC, "COLLECTION_SPEC",
            Modifier.PRIVATE, Modifier.STATIC, Modifier.FINAL);
        if (doc.ttlField().isPresent()) {
            specField.initializer(
                "new $T($S, $L, $L, $T.of($S))",
                DOCUMENT_COLLECTION_SPEC,
                doc.collectionName(),
                idsInit.build(),
                fieldsInit.build(),
                Optional.class,
                doc.ttlField().get());
        } else {
            specField.initializer(
                "new $T($S, $L, $L)",
                DOCUMENT_COLLECTION_SPEC,
                doc.collectionName(),
                idsInit.build(),
                fieldsInit.build());
        }
        builder.addField(specField.build());

        // Collect deduplicated custom DocumentCodec fields across top-level and nested shapes
        Map<String, String> codecFields = new LinkedHashMap<>();
        collectCodecs(allFields, codecFields);
        for (Map.Entry<String, String> entry : codecFields.entrySet()) {
            ClassName codecClass = ClassName.bestGuess(entry.getKey());
            builder.addField(FieldSpec.builder(codecClass, entry.getValue(), Modifier.PRIVATE, Modifier.FINAL)
                .initializer("new $T()", codecClass)
                .build());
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

        // collectionSpec()
        builder.addMethod(MethodSpec.methodBuilder("collectionSpec")
            .addAnnotation(Override.class)
            .addModifiers(Modifier.PUBLIC)
            .returns(DOCUMENT_COLLECTION_SPEC)
            .addStatement("return COLLECTION_SPEC")
            .build());

        // bindId(T value, DocumentSink sink)
        MethodSpec.Builder bindId = MethodSpec.methodBuilder("bindId")
            .addAnnotation(Override.class)
            .addModifiers(Modifier.PUBLIC)
            .addParameter(targetClassName, "value")
            .addParameter(DOCUMENT_SINK, "sink")
            .addStatement("$T.requireNonNull(value, $S)", Objects.class, "value must not be null")
            .addStatement("$T.requireNonNull(sink, $S)", Objects.class, "sink must not be null");

        int[] varCounter = new int[] {0};
        if (!doc.compositeId()) {
            ResolvedField pk = doc.idFields().getFirst();
            String expr = "value." + pk.accessorExpression();
            if (!pk.primitive()) {
                String idVar = "pkValue";
                bindId.addStatement("var $L = $L", idVar, expr);
                bindId.beginControlFlow("if ($L == null)", idVar)
                    .addStatement("throw new $T($S)", IllegalStateException.class,
                        "Document snapshot primary key '" + pk.propertyName() + "' on '"
                            + targetClassName.simpleName() + "' must not be null")
                    .endControlFlow();
                if (pk.shape() instanceof CustomCodecShape codecShape) {
                    String codecField = codecFields.get(codecShape.codecClassName());
                    String encVar = "pkEnc_" + (++varCounter[0]);
                    bindId.addStatement("var $L = $L.encode($L)", encVar, codecField, idVar);
                    bindId.beginControlFlow("if ($L == null || $L.isEmpty())", encVar, encVar)
                        .addStatement("throw new $T($S)", IllegalStateException.class,
                            "Document snapshot primary key codec for '" + pk.propertyName() + "' on '"
                                + targetClassName.simpleName() + "' returned empty")
                        .endControlFlow();
                    bindId.addStatement("$L.putValue($S, $L.get())", "sink", "_id", encVar);
                } else {
                    emitPutField(bindId, "sink", "_id", idVar, pk.shape(), codecFields, varCounter);
                }
            } else {
                emitPutField(bindId, "sink", "_id", expr, pk.shape(), codecFields, varCounter);
            }
        } else {
            bindId.beginControlFlow("sink.putDocument($S, idSink ->", "_id");
            for (ResolvedField pk : doc.idFields()) {
                String expr = "value." + pk.accessorExpression();
                if (!pk.primitive()) {
                    String idVar = "pk_" + (++varCounter[0]);
                    bindId.addStatement("var $L = $L", idVar, expr);
                    bindId.beginControlFlow("if ($L == null)", idVar)
                        .addStatement("throw new $T($S)", IllegalStateException.class,
                            "Composite document snapshot primary key component '" + pk.propertyName() + "' on '"
                                + targetClassName.simpleName() + "' must not be null")
                        .endControlFlow();
                    if (pk.shape() instanceof CustomCodecShape codecShape) {
                        String codecField = codecFields.get(codecShape.codecClassName());
                        String encVar = "pkEnc_" + (++varCounter[0]);
                        bindId.addStatement("var $L = $L.encode($L)", encVar, codecField, idVar);
                        bindId.beginControlFlow("if ($L == null || $L.isEmpty())", encVar, encVar)
                            .addStatement("throw new $T($S)", IllegalStateException.class,
                                "Composite document snapshot primary key codec for '" + pk.propertyName() + "' on '"
                                    + targetClassName.simpleName() + "' returned empty")
                            .endControlFlow();
                        bindId.addStatement("$L.putValue($S, $L.get())", "idSink", pk.fieldName(), encVar);
                    } else {
                        emitPutField(bindId, "idSink", pk.fieldName(), idVar, pk.shape(), codecFields, varCounter);
                    }
                } else {
                    emitPutField(bindId, "idSink", pk.fieldName(), expr, pk.shape(), codecFields, varCounter);
                }
            }
            bindId.endControlFlow(")");
        }
        builder.addMethod(bindId.build());

        // bindFields(T value, DocumentSink sink)
        MethodSpec.Builder bindFields = MethodSpec.methodBuilder("bindFields")
            .addAnnotation(Override.class)
            .addModifiers(Modifier.PUBLIC)
            .addParameter(targetClassName, "value")
            .addParameter(DOCUMENT_SINK, "sink")
            .addStatement("$T.requireNonNull(value, $S)", Objects.class, "value must not be null")
            .addStatement("$T.requireNonNull(sink, $S)", Objects.class, "sink must not be null");

        boolean singleConventionalId = !doc.compositeId()
            && ("id".equals(doc.idFields().getFirst().fieldName()) || "_id".equals(doc.idFields().getFirst().fieldName()));

        for (ResolvedField field : allFields) {
            if (singleConventionalId && field.idField()) {
                // Single conventional id/_id is emitted exclusively via bindId as "_id".
                continue;
            }
            String expr = "value." + field.accessorExpression();
            if (field.ttlField()) {
                emitPutTtlField(bindFields, "sink", field.fieldName(), expr, field.shape(), varCounter);
            } else {
                emitPutField(bindFields, "sink", field.fieldName(), expr, field.shape(), codecFields, varCounter);
            }
        }
        builder.addMethod(bindFields.build());

        try {
            JavaFile.builder(packageName, builder.build())
                .build()
                .writeTo(outputDir);
        } catch (IOException e) {
            ctx.getCompilerDiagnostics().error(
                "Failed to generate SnapshotDocumentAdapter for '" + targetClassName.canonicalName()
                    + "': " + e.getMessage());
        }
    }

    private void emitPutTtlField(
        MethodSpec.Builder method,
        String sinkVar,
        String fieldName,
        String expr,
        ValueShape shape,
        int[] varCounter
    ) {
        if (shape instanceof OptionalShape opt && opt.elementShape() instanceof ScalarShape scalar) {
            String optVar = "ttlOpt_" + (++varCounter[0]);
            method.addStatement("var $L = $L", optVar, expr);
            method.beginControlFlow("if ($L != null && $L.isPresent())", optVar, optVar);
            switch (scalar.kind()) {
                case INSTANT -> method.addStatement("$L.putTtlEpochSeconds($S, $L.get().getEpochSecond())",
                    sinkVar, fieldName, optVar);
                case OFFSET_DATE_TIME -> method.addStatement("$L.putTtlEpochSeconds($S, $L.get().toEpochSecond())",
                    sinkVar, fieldName, optVar);
                case LONG -> method.addStatement("$L.putTtlEpochSeconds($S, $L.get())",
                    sinkVar, fieldName, optVar);
                default -> throw new IllegalStateException("Unexpected @SnapshotTtl scalar kind: " + scalar.kind());
            }
            method.endControlFlow();
            return;
        }
        if (shape instanceof ScalarShape scalar) {
            switch (scalar.kind()) {
                case INSTANT -> {
                    String valVar = "ttl_" + (++varCounter[0]);
                    method.addStatement("var $L = $L", valVar, expr);
                    method.addStatement("$L.putTtlEpochSeconds($S, $L == null ? null : $L.getEpochSecond())",
                        sinkVar, fieldName, valVar, valVar);
                }
                case OFFSET_DATE_TIME -> {
                    String valVar = "ttl_" + (++varCounter[0]);
                    method.addStatement("var $L = $L", valVar, expr);
                    method.addStatement("$L.putTtlEpochSeconds($S, $L == null ? null : $L.toEpochSecond())",
                        sinkVar, fieldName, valVar, valVar);
                }
                case LONG -> method.addStatement("$L.putTtlEpochSeconds($S, $L)", sinkVar, fieldName, expr);
                default -> throw new IllegalStateException("Unexpected @SnapshotTtl scalar kind: " + scalar.kind());
            }
        }
    }

    private void emitPutField(
        MethodSpec.Builder method,
        String sinkVar,
        String fieldName,
        String expr,
        ValueShape shape,
        Map<String, String> codecFields,
        int[] varCounter
    ) {
        if (shape instanceof ScalarShape scalar) {
            emitPutScalar(method, sinkVar, fieldName, expr, scalar);
            return;
        }
        if (shape instanceof CustomCodecShape codec) {
            String field = codecFields.get(codec.codecClassName());
            method.addStatement("$T.putWithCodec($L, $S, $L, $L)", BUILT_IN_CODECS, sinkVar, fieldName, field, expr);
            return;
        }
        if (shape instanceof OptionalShape opt) {
            // ADR-0016: Optional.empty() omits the field (absent != explicit null).
            String optVar = "opt_" + (++varCounter[0]);
            method.addStatement("var $L = $L", optVar, expr);
            method.beginControlFlow("if ($L != null && $L.isPresent())", optVar, optVar);
            emitPutField(method, sinkVar, fieldName, optVar + ".get()", opt.elementShape(), codecFields, varCounter);
            method.endControlFlow();
            return;
        }
        if (shape instanceof CollectionShape col) {
            String colVar = "col_" + (++varCounter[0]);
            String arrSink = "arr_" + (++varCounter[0]);
            String itemVar = "el_" + (++varCounter[0]);
            method.addStatement("var $L = $L", colVar, expr);
            method.beginControlFlow("if ($L == null)", colVar)
                .addStatement("$L.putNull($S)", sinkVar, fieldName)
                .nextControlFlow("else")
                .beginControlFlow("$L.putArray($S, $L ->", sinkVar, fieldName, arrSink)
                .beginControlFlow("for (var $L : $L)", itemVar, colVar);
            emitAddArrayElement(method, arrSink, itemVar, col.elementShape(), codecFields, varCounter);
            method.endControlFlow()
                .endControlFlow(")")
                .endControlFlow();
            return;
        }
        if (shape instanceof MapShape map) {
            String mapVar = "map_" + (++varCounter[0]);
            String mapSink = "ms_" + (++varCounter[0]);
            String entryVar = "e_" + (++varCounter[0]);
            method.addStatement("var $L = $L", mapVar, expr);
            method.beginControlFlow("if ($L == null)", mapVar)
                .addStatement("$L.putNull($S)", sinkVar, fieldName)
                .nextControlFlow("else")
                .beginControlFlow("$L.putDocument($S, $L ->", sinkVar, fieldName, mapSink)
                .beginControlFlow("for (var $L : $L.entrySet())", entryVar, mapVar)
                .beginControlFlow("if ($L.getKey() == null)", entryVar)
                .addStatement("throw new $T($S)", IllegalArgumentException.class,
                    "Document map field '" + fieldName + "' must not contain null keys")
                .endControlFlow();
            emitPutDynamicField(method, mapSink, entryVar + ".getKey()", entryVar + ".getValue()",
                map.valueShape(), codecFields, varCounter);
            method.endControlFlow()
                .endControlFlow(")")
                .endControlFlow();
            return;
        }
        if (shape instanceof NestedObjectShape nested) {
            String objVar = "obj_" + (++varCounter[0]);
            String childSink = "ns_" + (++varCounter[0]);
            method.addStatement("var $L = $L", objVar, expr);
            method.beginControlFlow("if ($L == null)", objVar)
                .addStatement("$L.putNull($S)", sinkVar, fieldName)
                .nextControlFlow("else")
                .beginControlFlow("$L.putDocument($S, $L ->", sinkVar, fieldName, childSink);
            for (ResolvedField child : nested.fields()) {
                emitPutField(method, childSink, child.fieldName(),
                    objVar + "." + child.accessorExpression(), child.shape(), codecFields, varCounter);
            }
            method.endControlFlow(")")
                .endControlFlow();
            return;
        }
        if (shape instanceof SealedUnionShape union) {
            String unionVar = "u_" + (++varCounter[0]);
            String childSink = "us_" + (++varCounter[0]);
            method.addStatement("var $L = $L", unionVar, expr);
            method.beginControlFlow("if ($L == null)", unionVar)
                .addStatement("$L.putNull($S)", sinkVar, fieldName)
                .nextControlFlow("else")
                .beginControlFlow("$L.putDocument($S, $L ->", sinkVar, fieldName, childSink);
            emitUnionSwitch(method, childSink, unionVar, union, codecFields, varCounter);
            method.endControlFlow(")")
                .endControlFlow();
        }
    }

    private void emitPutDynamicField(
        MethodSpec.Builder method,
        String sinkVar,
        String keyExpr,
        String valueExpr,
        ValueShape shape,
        Map<String, String> codecFields,
        int[] varCounter
    ) {
        if (shape instanceof ScalarShape scalar) {
            emitPutScalarDynamic(method, sinkVar, keyExpr, valueExpr, scalar);
            return;
        }
        if (shape instanceof CustomCodecShape codec) {
            String field = codecFields.get(codec.codecClassName());
            method.addStatement("$T.putWithCodec($L, $L, $L, $L)", BUILT_IN_CODECS, sinkVar, keyExpr, field, valueExpr);
            return;
        }
        if (shape instanceof OptionalShape opt) {
            String optVar = "opt_" + (++varCounter[0]);
            method.addStatement("var $L = $L", optVar, valueExpr);
            method.beginControlFlow("if ($L != null && $L.isPresent())", optVar, optVar);
            emitPutDynamicField(method, sinkVar, keyExpr, optVar + ".get()", opt.elementShape(), codecFields, varCounter);
            method.endControlFlow();
            return;
        }
        if (shape instanceof CollectionShape col) {
            String colVar = "col_" + (++varCounter[0]);
            String arrSink = "arr_" + (++varCounter[0]);
            String itemVar = "el_" + (++varCounter[0]);
            method.addStatement("var $L = $L", colVar, valueExpr);
            method.beginControlFlow("if ($L == null)", colVar)
                .addStatement("$L.putNull($L)", sinkVar, keyExpr)
                .nextControlFlow("else")
                .beginControlFlow("$L.putArray($L, $L ->", sinkVar, keyExpr, arrSink)
                .beginControlFlow("for (var $L : $L)", itemVar, colVar);
            emitAddArrayElement(method, arrSink, itemVar, col.elementShape(), codecFields, varCounter);
            method.endControlFlow()
                .endControlFlow(")")
                .endControlFlow();
            return;
        }
        if (shape instanceof MapShape map) {
            String mapVar = "map_" + (++varCounter[0]);
            String mapSink = "ms_" + (++varCounter[0]);
            String entryVar = "e_" + (++varCounter[0]);
            method.addStatement("var $L = $L", mapVar, valueExpr);
            method.beginControlFlow("if ($L == null)", mapVar)
                .addStatement("$L.putNull($L)", sinkVar, keyExpr)
                .nextControlFlow("else")
                .beginControlFlow("$L.putDocument($L, $L ->", sinkVar, keyExpr, mapSink)
                .beginControlFlow("for (var $L : $L.entrySet())", entryVar, mapVar)
                .beginControlFlow("if ($L.getKey() == null)", entryVar)
                .addStatement("throw new $T($S)", IllegalArgumentException.class, "Document map must not contain null keys")
                .endControlFlow();
            emitPutDynamicField(method, mapSink, entryVar + ".getKey()", entryVar + ".getValue()",
                map.valueShape(), codecFields, varCounter);
            method.endControlFlow()
                .endControlFlow(")")
                .endControlFlow();
            return;
        }
        if (shape instanceof NestedObjectShape nested) {
            String objVar = "obj_" + (++varCounter[0]);
            String childSink = "ns_" + (++varCounter[0]);
            method.addStatement("var $L = $L", objVar, valueExpr);
            method.beginControlFlow("if ($L == null)", objVar)
                .addStatement("$L.putNull($L)", sinkVar, keyExpr)
                .nextControlFlow("else")
                .beginControlFlow("$L.putDocument($L, $L ->", sinkVar, keyExpr, childSink);
            for (ResolvedField child : nested.fields()) {
                emitPutField(method, childSink, child.fieldName(),
                    objVar + "." + child.accessorExpression(), child.shape(), codecFields, varCounter);
            }
            method.endControlFlow(")")
                .endControlFlow();
            return;
        }
        if (shape instanceof SealedUnionShape union) {
            String unionVar = "u_" + (++varCounter[0]);
            String childSink = "us_" + (++varCounter[0]);
            method.addStatement("var $L = $L", unionVar, valueExpr);
            method.beginControlFlow("if ($L == null)", unionVar)
                .addStatement("$L.putNull($L)", sinkVar, keyExpr)
                .nextControlFlow("else")
                .beginControlFlow("$L.putDocument($L, $L ->", sinkVar, keyExpr, childSink);
            emitUnionSwitch(method, childSink, unionVar, union, codecFields, varCounter);
            method.endControlFlow(")")
                .endControlFlow();
        }
    }

    private void emitAddArrayElement(
        MethodSpec.Builder method,
        String arrSink,
        String itemExpr,
        ValueShape shape,
        Map<String, String> codecFields,
        int[] varCounter
    ) {
        if (shape instanceof ScalarShape scalar) {
            emitAddScalar(method, arrSink, itemExpr, scalar);
            return;
        }
        if (shape instanceof CustomCodecShape codec) {
            String field = codecFields.get(codec.codecClassName());
            method.addStatement("$T.addWithCodec($L, $L, $L)", BUILT_IN_CODECS, arrSink, field, itemExpr);
            return;
        }
        if (shape instanceof OptionalShape opt) {
            String optVar = "opt_" + (++varCounter[0]);
            method.addStatement("var $L = $L", optVar, itemExpr);
            method.beginControlFlow("if ($L == null || $L.isEmpty())", optVar, optVar)
                .addStatement("$L.addNull()", arrSink)
                .nextControlFlow("else");
            emitAddArrayElement(method, arrSink, optVar + ".get()", opt.elementShape(), codecFields, varCounter);
            method.endControlFlow();
            return;
        }
        if (shape instanceof CollectionShape col) {
            String innerArr = "arr_" + (++varCounter[0]);
            String innerItem = "el_" + (++varCounter[0]);
            method.beginControlFlow("if ($L == null)", itemExpr)
                .addStatement("$L.addNull()", arrSink)
                .nextControlFlow("else")
                .beginControlFlow("$L.addArray($L ->", arrSink, innerArr)
                .beginControlFlow("for (var $L : $L)", innerItem, itemExpr);
            emitAddArrayElement(method, innerArr, innerItem, col.elementShape(), codecFields, varCounter);
            method.endControlFlow()
                .endControlFlow(")")
                .endControlFlow();
            return;
        }
        if (shape instanceof MapShape map) {
            String mapSink = "ms_" + (++varCounter[0]);
            String entryVar = "e_" + (++varCounter[0]);
            method.beginControlFlow("if ($L == null)", itemExpr)
                .addStatement("$L.addNull()", arrSink)
                .nextControlFlow("else")
                .beginControlFlow("$L.addDocument($L ->", arrSink, mapSink)
                .beginControlFlow("for (var $L : $L.entrySet())", entryVar, itemExpr)
                .beginControlFlow("if ($L.getKey() == null)", entryVar)
                .addStatement("throw new $T($S)", IllegalArgumentException.class, "Document map must not contain null keys")
                .endControlFlow();
            emitPutDynamicField(method, mapSink, entryVar + ".getKey()", entryVar + ".getValue()",
                map.valueShape(), codecFields, varCounter);
            method.endControlFlow()
                .endControlFlow(")")
                .endControlFlow();
            return;
        }
        if (shape instanceof NestedObjectShape nested) {
            String childSink = "ns_" + (++varCounter[0]);
            method.beginControlFlow("if ($L == null)", itemExpr)
                .addStatement("$L.addNull()", arrSink)
                .nextControlFlow("else")
                .beginControlFlow("$L.addDocument($L ->", arrSink, childSink);
            for (ResolvedField child : nested.fields()) {
                emitPutField(method, childSink, child.fieldName(),
                    itemExpr + "." + child.accessorExpression(), child.shape(), codecFields, varCounter);
            }
            method.endControlFlow(")")
                .endControlFlow();
            return;
        }
        if (shape instanceof SealedUnionShape union) {
            String childSink = "us_" + (++varCounter[0]);
            method.beginControlFlow("if ($L == null)", itemExpr)
                .addStatement("$L.addNull()", arrSink)
                .nextControlFlow("else")
                .beginControlFlow("$L.addDocument($L ->", arrSink, childSink);
            emitUnionSwitch(method, childSink, itemExpr, union, codecFields, varCounter);
            method.endControlFlow(")")
                .endControlFlow();
        }
    }

    private void emitUnionSwitch(
        MethodSpec.Builder method,
        String sinkVar,
        String unionExpr,
        SealedUnionShape union,
        Map<String, String> codecFields,
        int[] varCounter
    ) {
        method.beginControlFlow("switch ($L)", unionExpr);
        for (UnionVariant variant : union.variants()) {
            String varName = "v_" + (++varCounter[0]);
            ClassName variantClass = ClassName.get(variant.typeElement());
            method.beginControlFlow("case $T $L ->", variantClass, varName);
            method.addStatement("$L.putString($S, $S)", sinkVar, "_type", variant.discriminator());
            for (ResolvedField field : variant.fields()) {
                emitPutField(method, sinkVar, field.fieldName(),
                    varName + "." + field.accessorExpression(), field.shape(), codecFields, varCounter);
            }
            method.endControlFlow();
        }
        method.endControlFlow();
    }

    private static void emitPutScalar(
        MethodSpec.Builder method,
        String sinkVar,
        String fieldName,
        String expr,
        ScalarShape scalar
    ) {
        switch (scalar.kind()) {
            case STRING -> method.addStatement("$L.putString($S, $L)", sinkVar, fieldName, expr);
            case BOOLEAN -> method.addStatement("$L.putBoolean($S, $L)", sinkVar, fieldName, expr);
            case INT -> {
                if (scalar.widenToInt() && !scalar.primitive()) {
                    method.addStatement("$L.putInt($S, $L == null ? null : $L.intValue())", sinkVar, fieldName, expr, expr);
                } else if (scalar.widenToInt()) {
                    method.addStatement("$L.putInt($S, (int) $L)", sinkVar, fieldName, expr);
                } else {
                    method.addStatement("$L.putInt($S, $L)", sinkVar, fieldName, expr);
                }
            }
            case LONG -> method.addStatement("$L.putLong($S, $L)", sinkVar, fieldName, expr);
            case DOUBLE -> {
                if (scalar.widenToDouble() && !scalar.primitive()) {
                    method.addStatement("$L.putDouble($S, $L == null ? null : $L.doubleValue())", sinkVar, fieldName, expr, expr);
                } else if (scalar.widenToDouble()) {
                    method.addStatement("$L.putDouble($S, (double) $L)", sinkVar, fieldName, expr);
                } else {
                    method.addStatement("$L.putDouble($S, $L)", sinkVar, fieldName, expr);
                }
            }
            case DECIMAL -> method.addStatement("$L.putDecimal($S, $L)", sinkVar, fieldName, expr);
            case INSTANT -> method.addStatement("$L.putInstant($S, $L)", sinkVar, fieldName, expr);
            case LOCAL_DATE -> method.addStatement("$L.putLocalDate($S, $L)", sinkVar, fieldName, expr);
            case LOCAL_DATE_TIME -> method.addStatement("$L.putLocalDateTime($S, $L)", sinkVar, fieldName, expr);
            case OFFSET_DATE_TIME -> method.addStatement("$L.putOffsetDateTime($S, $L)", sinkVar, fieldName, expr);
            case UUID -> method.addStatement("$L.putUuid($S, $L)", sinkVar, fieldName, expr);
            case BYTES -> method.addStatement("$L.putBytes($S, $L)", sinkVar, fieldName, expr);
            case CURRENCY -> method.addStatement("$T.putCurrency($L, $S, $L)", BUILT_IN_CODECS, sinkVar, fieldName, expr);
            case PATH -> method.addStatement("$T.putPath($L, $S, $L)", BUILT_IN_CODECS, sinkVar, fieldName, expr);
            case ENUM -> method.addStatement("$T.putEnum($L, $S, $L)", BUILT_IN_CODECS, sinkVar, fieldName, expr);
            case PAYLOAD_REFERENCE -> method.addStatement("$T.putPayloadReference($L, $S, $L)", BUILT_IN_CODECS, sinkVar, fieldName, expr);
        }
    }

    private static void emitPutScalarDynamic(
        MethodSpec.Builder method,
        String sinkVar,
        String keyExpr,
        String expr,
        ScalarShape scalar
    ) {
        switch (scalar.kind()) {
            case STRING -> method.addStatement("$L.putString($L, $L)", sinkVar, keyExpr, expr);
            case BOOLEAN -> method.addStatement("$L.putBoolean($L, $L)", sinkVar, keyExpr, expr);
            case INT -> {
                if (scalar.widenToInt() && !scalar.primitive()) {
                    method.addStatement("$L.putInt($L, $L == null ? null : $L.intValue())", sinkVar, keyExpr, expr, expr);
                } else {
                    method.addStatement("$L.putInt($L, $L)", sinkVar, keyExpr, expr);
                }
            }
            case LONG -> method.addStatement("$L.putLong($L, $L)", sinkVar, keyExpr, expr);
            case DOUBLE -> {
                if (scalar.widenToDouble() && !scalar.primitive()) {
                    method.addStatement("$L.putDouble($L, $L == null ? null : $L.doubleValue())", sinkVar, keyExpr, expr, expr);
                } else {
                    method.addStatement("$L.putDouble($L, $L)", sinkVar, keyExpr, expr);
                }
            }
            case DECIMAL -> method.addStatement("$L.putDecimal($L, $L)", sinkVar, keyExpr, expr);
            case INSTANT -> method.addStatement("$L.putInstant($L, $L)", sinkVar, keyExpr, expr);
            case LOCAL_DATE -> method.addStatement("$L.putLocalDate($L, $L)", sinkVar, keyExpr, expr);
            case LOCAL_DATE_TIME -> method.addStatement("$L.putLocalDateTime($L, $L)", sinkVar, keyExpr, expr);
            case OFFSET_DATE_TIME -> method.addStatement("$L.putOffsetDateTime($L, $L)", sinkVar, keyExpr, expr);
            case UUID -> method.addStatement("$L.putUuid($L, $L)", sinkVar, keyExpr, expr);
            case BYTES -> method.addStatement("$L.putBytes($L, $L)", sinkVar, keyExpr, expr);
            case CURRENCY -> method.addStatement("$T.putCurrency($L, $L, $L)", BUILT_IN_CODECS, sinkVar, keyExpr, expr);
            case PATH -> method.addStatement("$T.putPath($L, $L, $L)", BUILT_IN_CODECS, sinkVar, keyExpr, expr);
            case ENUM -> method.addStatement("$T.putEnum($L, $L, $L)", BUILT_IN_CODECS, sinkVar, keyExpr, expr);
            case PAYLOAD_REFERENCE -> method.addStatement("$T.putPayloadReference($L, $L, $L)", BUILT_IN_CODECS, sinkVar, keyExpr, expr);
        }
    }

    private static void emitAddScalar(
        MethodSpec.Builder method,
        String arrSink,
        String expr,
        ScalarShape scalar
    ) {
        switch (scalar.kind()) {
            case STRING -> method.addStatement("$L.addString($L)", arrSink, expr);
            case BOOLEAN -> method.addStatement("$L.addBoolean($L)", arrSink, expr);
            case INT -> {
                if (scalar.widenToInt() && !scalar.primitive()) {
                    method.addStatement("$L.addInt($L == null ? null : $L.intValue())", arrSink, expr, expr);
                } else {
                    method.addStatement("$L.addInt($L)", arrSink, expr);
                }
            }
            case LONG -> method.addStatement("$L.addLong($L)", arrSink, expr);
            case DOUBLE -> {
                if (scalar.widenToDouble() && !scalar.primitive()) {
                    method.addStatement("$L.addDouble($L == null ? null : $L.doubleValue())", arrSink, expr, expr);
                } else {
                    method.addStatement("$L.addDouble($L)", arrSink, expr);
                }
            }
            case DECIMAL -> method.addStatement("$L.addDecimal($L)", arrSink, expr);
            case INSTANT -> method.addStatement("$L.addInstant($L)", arrSink, expr);
            case LOCAL_DATE -> method.addStatement("$L.addLocalDate($L)", arrSink, expr);
            case LOCAL_DATE_TIME -> method.addStatement("$L.addLocalDateTime($L)", arrSink, expr);
            case OFFSET_DATE_TIME -> method.addStatement("$L.addOffsetDateTime($L)", arrSink, expr);
            case UUID -> method.addStatement("$L.addUuid($L)", arrSink, expr);
            case BYTES -> method.addStatement("$L.addBytes($L)", arrSink, expr);
            case CURRENCY -> method.addStatement("$T.addCurrency($L, $L)", BUILT_IN_CODECS, arrSink, expr);
            case PATH -> method.addStatement("$T.addPath($L, $L)", BUILT_IN_CODECS, arrSink, expr);
            case ENUM -> method.addStatement("$T.addEnum($L, $L)", BUILT_IN_CODECS, arrSink, expr);
            case PAYLOAD_REFERENCE -> method.addStatement("$T.addPayloadReference($L, $L)", BUILT_IN_CODECS, arrSink, expr);
        }
    }

    private static void collectCodecs(List<ResolvedField> fields, Map<String, String> out) {
        for (ResolvedField field : fields) {
            collectShapeCodecs(field.shape(), out);
        }
    }

    private static void collectShapeCodecs(ValueShape shape, Map<String, String> out) {
        if (shape instanceof CustomCodecShape codec) {
            out.computeIfAbsent(codec.codecClassName(), ignored -> "codec" + (out.size() + 1));
        } else if (shape instanceof OptionalShape opt) {
            collectShapeCodecs(opt.elementShape(), out);
        } else if (shape instanceof CollectionShape col) {
            collectShapeCodecs(col.elementShape(), out);
        } else if (shape instanceof MapShape map) {
            collectShapeCodecs(map.valueShape(), out);
        } else if (shape instanceof NestedObjectShape nested) {
            collectCodecs(nested.fields(), out);
        } else if (shape instanceof SealedUnionShape union) {
            for (UnionVariant variant : union.variants()) {
                collectCodecs(variant.fields(), out);
            }
        }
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
