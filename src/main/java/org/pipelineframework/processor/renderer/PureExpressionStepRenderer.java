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
import java.util.Map;
import java.util.Objects;
import javax.lang.model.element.Modifier;

import com.squareup.javapoet.AnnotationSpec;
import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.CodeBlock;
import com.squareup.javapoet.JavaFile;
import com.squareup.javapoet.MethodSpec;
import com.squareup.javapoet.ParameterizedTypeName;
import com.squareup.javapoet.TypeName;
import com.squareup.javapoet.TypeSpec;
import org.pipelineframework.config.expression.InlineRejectSpec;
import org.pipelineframework.config.expression.InlineStepContract;
import org.pipelineframework.config.expression.InlineStepKind;
import org.pipelineframework.config.template.PipelineTemplateTypeModel;
import org.pipelineframework.parallelism.OrderingRequirement;
import org.pipelineframework.parallelism.ThreadSafety;
import org.pipelineframework.processor.ir.GenerationTarget;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.phase.NamingPolicy;
import org.pipelineframework.processor.util.ResourceNameUtils;

/**
 * Renders pure inline expression steps ({@code .project}, {@code .route}, {@code .guard})
 * into zero-allocation Quarkus CDI {@code StepOneToOne} beans (ADR-0097).
 */
public class PureExpressionStepRenderer {

    private static final ClassName NON_RETRYABLE = ClassName.get("org.pipelineframework.step", "NonRetryableException");

    public GenerationTarget target() {
        return GenerationTarget.EXPRESSION_STEP;
    }

    /**
     * Computes the deterministic generated class name for an inline expression step.
     */
    public static ClassName classNameFor(PipelineStepModel model) {
        String baseName = ResourceNameUtils.normalizeBaseName(model.generatedName());
        return ClassName.get(model.servicePackage() + NamingPolicy.PIPELINE_PACKAGE_SUFFIX, baseName + "ExpressionStep");
    }

    public void render(PipelineStepModel model, GenerationContext ctx) throws IOException {
        Objects.requireNonNull(model, "model must not be null");
        Objects.requireNonNull(ctx, "ctx must not be null");
        InlineStepContract contract = model.inlineExpression().orElseThrow(() ->
            new IllegalArgumentException("EXPRESSION_STEP target requires an InlineStepContract"));
        PipelineTemplateTypeModel typeModel = ctx.canonicalTypeModel().orElseThrow(() ->
            new IllegalStateException("Pure inline expression rendering requires canonical v3 type metadata"));

        ClassName generatedClass = classNameFor(model);
        TypeName inputType = model.inboundDomainType();
        TypeName outputType = model.outboundDomainType();
        PureExprJavaEmitter emitter = new PureExprJavaEmitter(typeModel, ctx.pipelineBasePackage());

        Map<String, String> env = Map.of(contract.inputParam(), contract.inputTypeName());
        MethodSpec.Builder applyMethod = MethodSpec.methodBuilder("applyOneToOne")
            .addAnnotation(Override.class)
            .addModifiers(Modifier.PUBLIC)
            .returns(ParameterizedTypeName.get(RuntimeSymbols.UNI, outputType))
            .addParameter(inputType, contract.inputParam());

        if (contract.kind() == InlineStepKind.GUARD) {
            InlineRejectSpec reject = contract.rejectSpec().orElseThrow();
            CodeBlock predicate = emitter.emitAs(contract.body(), env, "bool");
            CodeBlock reason = emitter.emitAs(reject.reason(), env, "string");
            applyMethod
                .beginControlFlow("if (!($L))", predicate)
                .addStatement("return $T.createFrom().failure(new $T($S + \": \" + $L))",
                    RuntimeSymbols.UNI, NON_RETRYABLE, reject.code(), reason)
                .endControlFlow()
                .addStatement("return $T.createFrom().item($L)", RuntimeSymbols.UNI, contract.inputParam());
        } else {
            CodeBlock resultExpr = emitter.emitAs(contract.body(), env, contract.outputTypeName());
            applyMethod.addStatement("return $T.createFrom().item($L)", RuntimeSymbols.UNI, resultExpr);
        }

        MethodSpec shouldRetry = MethodSpec.methodBuilder("shouldRetry")
            .addAnnotation(Override.class)
            .addModifiers(Modifier.PUBLIC)
            .returns(boolean.class)
            .addParameter(Throwable.class, "failure")
            .beginControlFlow("if (failure instanceof $T || failure instanceof $T)", NON_RETRYABLE, ArithmeticException.class)
            .addStatement("return false")
            .endControlFlow()
            .addStatement("return super.shouldRetry(failure)")
            .build();

        TypeSpec.Builder type = TypeSpec.classBuilder(generatedClass.simpleName())
            .addModifiers(Modifier.PUBLIC)
            .addJavadoc("Generated pure inline expression step ({@code $L}, fingerprint {@code $L}).\n",
                contract.kind().name(), contract.canonicalFingerprint())
            .addAnnotation(AnnotationSpec.builder(ClassName.get("jakarta.enterprise.context", "Dependent")).build())
            .addAnnotation(AnnotationSpec.builder(RuntimeSymbols.UNREMOVABLE).build())
            .addAnnotation(AnnotationSpec.builder(ClassName.get("org.pipelineframework.annotation", "GeneratedRole"))
                .addMember("value", "$T.$L",
                    ClassName.get("org.pipelineframework.annotation", "GeneratedRole", "Role"),
                    ctx.role().name())
                .build())
            .addAnnotation(AnnotationSpec.builder(ClassName.get("org.pipelineframework.annotation", "ParallelismHint"))
                .addMember("ordering", "$T.$L", ClassName.get(OrderingRequirement.class), OrderingRequirement.RELAXED.name())
                .addMember("threadSafety", "$T.$L", ClassName.get(ThreadSafety.class), ThreadSafety.SAFE.name())
                .build())
            .superclass(ClassName.get("org.pipelineframework.step", "ConfigurableStep"))
            .addSuperinterface(ParameterizedTypeName.get(RuntimeSymbols.STEP_ONE_TO_ONE, inputType, outputType))
            .addMethod(MethodSpec.constructorBuilder().addModifiers(Modifier.PUBLIC).build())
            .addMethod(applyMethod.build())
            .addMethod(shouldRetry);

        JavaFile.builder(generatedClass.packageName(), type.build()).build().writeTo(ctx.outputDir());
    }
}
