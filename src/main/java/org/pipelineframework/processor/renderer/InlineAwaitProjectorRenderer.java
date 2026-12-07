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

package org.pipelineframework.processor.renderer;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import javax.lang.model.element.Modifier;

import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.CodeBlock;
import com.squareup.javapoet.JavaFile;
import com.squareup.javapoet.MethodSpec;
import com.squareup.javapoet.ParameterizedTypeName;
import com.squareup.javapoet.TypeName;
import com.squareup.javapoet.TypeSpec;
import org.pipelineframework.config.expression.InlineAwaitProjectorContract;
import org.pipelineframework.config.template.PipelineTemplateTypeModel;
import org.pipelineframework.processor.phase.NamingPolicy;
import org.pipelineframework.processor.util.ResourceNameUtils;

/**
 * Compiles an inline {@code await} completion projector into a public concrete
 * {@code AwaitCompletionProjector<I, C, O>} with a public no-arg constructor (ADR-0097).
 */
public class InlineAwaitProjectorRenderer {

    private static final ClassName AWAIT_PROJECTOR =
        ClassName.get("org.pipelineframework.awaitable", "AwaitCompletionProjector");
    private static final ClassName AWAIT_METADATA =
        ClassName.get("org.pipelineframework.awaitable", "AwaitCompletionMetadata");

    /**
     * Computes the deterministic generated class name for an inline await completion projector.
     */
    public static ClassName classNameFor(String basePackage, String stepName) {
        String normalized = ResourceNameUtils.normalizeBaseName(toPascal(stepName));
        String pkg = (basePackage == null || basePackage.isBlank())
            ? "pipeline"
            : basePackage + NamingPolicy.PIPELINE_PACKAGE_SUFFIX;
        return ClassName.get(pkg, normalized + "InlineAwaitProjector");
    }

    /**
     * Computes a definition-qualified generated class name for an inline await completion projector
     * so multiple local or imported definitions declaring an awaited step with the same name never collide.
     */
    public static ClassName classNameFor(String basePackage, String definitionId, String stepName) {
        if (definitionId == null || definitionId.isBlank() || "$root".equals(definitionId)) {
            return classNameFor(basePackage, stepName);
        }
        String normalized = ResourceNameUtils.normalizeBaseName(toPascal(stepName));
        String pkg = (basePackage == null || basePackage.isBlank())
            ? "pipeline"
            : basePackage + NamingPolicy.PIPELINE_PACKAGE_SUFFIX;
        return ClassName.get(pkg, normalized + "Def" + shortFingerprint(definitionId + "#" + stepName) + "InlineAwaitProjector");
    }

    private static String shortFingerprint(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 8);
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    public void render(
        ClassName generatedClass,
        InlineAwaitProjectorContract contract,
        TypeName pendingType,
        TypeName answerType,
        TypeName finalOutputType,
        GenerationContext ctx
    ) throws IOException {
        Objects.requireNonNull(generatedClass, "generatedClass must not be null");
        Objects.requireNonNull(contract, "contract must not be null");
        Objects.requireNonNull(ctx, "ctx must not be null");
        PipelineTemplateTypeModel typeModel = ctx.canonicalTypeModel().orElseThrow(() ->
            new IllegalStateException("Inline await projector rendering requires canonical v3 type metadata"));

        PureExprJavaEmitter emitter = new PureExprJavaEmitter(typeModel, ctx.pipelineBasePackage());
        Map<String, String> env = new LinkedHashMap<>();
        env.put(contract.pendingParam(), contract.pendingTypeName());
        env.put(contract.answerParam(), contract.answerTypeName());
        CodeBlock bodyExpr = emitter.emitAs(contract.body(), env, contract.outputTypeName());

        MethodSpec projectMethod = MethodSpec.methodBuilder("project")
            .addAnnotation(Override.class)
            .addModifiers(Modifier.PUBLIC)
            .returns(finalOutputType)
            .addParameter(pendingType, contract.pendingParam())
            .addParameter(answerType, contract.answerParam())
            .addParameter(AWAIT_METADATA, "__tpfMetadata")
            .addStatement("return $L", bodyExpr)
            .build();

        TypeSpec type = TypeSpec.classBuilder(generatedClass.simpleName())
            .addModifiers(Modifier.PUBLIC, Modifier.FINAL)
            .addJavadoc("Generated pure inline await completion projector (fingerprint {@code $L}).\n",
                contract.canonicalFingerprint())
            .addSuperinterface(ParameterizedTypeName.get(AWAIT_PROJECTOR, pendingType, answerType, finalOutputType))
            .addMethod(MethodSpec.constructorBuilder().addModifiers(Modifier.PUBLIC).build())
            .addMethod(projectMethod)
            .build();

        JavaFile.builder(generatedClass.packageName(), type).build().writeTo(ctx.outputDir());
    }

    private static String toPascal(String raw) {
        String[] parts = raw.replaceAll("([a-z0-9])([A-Z])", "$1 $2").split("[^A-Za-z0-9]+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (!p.isEmpty()) {
                sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
            }
        }
        return sb.isEmpty() ? "Await" : sb.toString();
    }
}
