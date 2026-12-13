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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.lang.model.element.Modifier;

import com.squareup.javapoet.AnnotationSpec;
import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.CodeBlock;
import com.squareup.javapoet.FieldSpec;
import com.squareup.javapoet.JavaFile;
import com.squareup.javapoet.MethodSpec;
import com.squareup.javapoet.ParameterizedTypeName;
import com.squareup.javapoet.TypeName;
import com.squareup.javapoet.TypeSpec;
import org.pipelineframework.config.expression.InlineStepContract;
import org.pipelineframework.config.expression.InlineStepKind;
import org.pipelineframework.config.expression.PureExprCanonicalizer;
import org.pipelineframework.config.parallel.ParallelArmContract;
import org.pipelineframework.config.parallel.ParallelForkJoinContract;
import org.pipelineframework.config.template.PipelineTemplateTypeModel;
import org.pipelineframework.parallelism.OrderingRequirement;
import org.pipelineframework.parallelism.ThreadSafety;
import org.pipelineframework.processor.ir.GenerationTarget;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.PipelineTransport;
import org.pipelineframework.processor.phase.NamingPolicy;
import org.pipelineframework.processor.util.ClientStepClassNames;
import org.pipelineframework.processor.util.ResourceNameUtils;

/**
 * Renders structured single-engine {@code .par} fork-join steps into Quarkus CDI
 * {@code StepOneToOne} beans delegating concurrent execution and context-scope isolation to
 * {@code ParallelJoinSupport.combineAll(...)} (ADR-0098).
 */
public class ParallelJoinStepRenderer {

    private static final ClassName PARALLEL_JOIN_SUPPORT =
        ClassName.get("org.pipelineframework.runtime.parallel", "ParallelJoinSupport");
    private static final ClassName PARALLEL_ARM =
        ClassName.get("org.pipelineframework.runtime.parallel", "ParallelJoinSupport", "ParallelArm");
    private static final ClassName NON_RETRYABLE =
        ClassName.get("org.pipelineframework.step", "NonRetryableException");

    public GenerationTarget target() {
        return GenerationTarget.PARALLEL_JOIN_STEP;
    }

    /**
     * Computes the deterministic generated class name for a parallel fork-join step.
     */
    public static ClassName classNameFor(PipelineStepModel model) {
        String baseName = ResourceNameUtils.normalizeBaseName(model.generatedName());
        return ClassName.get(model.servicePackage() + NamingPolicy.PIPELINE_PACKAGE_SUFFIX, baseName + "ParallelJoinStep");
    }

    public void render(PipelineStepModel model, GenerationContext ctx) throws IOException {
        Objects.requireNonNull(model, "model must not be null");
        Objects.requireNonNull(ctx, "ctx must not be null");
        ParallelForkJoinContract contract = model.parallelContract().orElseThrow(() ->
            new IllegalArgumentException("PARALLEL_JOIN_STEP target requires a ParallelForkJoinContract"));
        PipelineTemplateTypeModel typeModel = ctx.canonicalTypeModel().orElseThrow(() ->
            new IllegalStateException("Parallel fork-join rendering requires canonical v3 type metadata"));

        ClassName generatedClass = classNameFor(model);
        TypeName inputType = model.inboundDomainType();
        TypeName outputType = model.outboundDomainType();
        PureExprJavaEmitter emitter = new PureExprJavaEmitter(typeModel, ctx.pipelineBasePackage());

        List<FieldSpec> injectedFields = new ArrayList<>();
        List<MethodSpec> armHelperMethods = new ArrayList<>();
        List<CodeBlock> armRegistrations = new ArrayList<>();

        int fieldCounter = 0;
        for (ParallelArmContract arm : contract.arms()) {
            String armMethodName = "executeArm_" + sanitizeIdent(arm.armName());
            ClassName armOutputClass = emitter.resolveJavaClass(arm.outputTypeName());
            MethodSpec.Builder armMethod = MethodSpec.methodBuilder(armMethodName)
                .addModifiers(Modifier.PRIVATE)
                .returns(ParameterizedTypeName.get(RuntimeSymbols.UNI, armOutputClass))
                .addParameter(inputType, "__armInput");

            armMethod.addStatement("$T<$T> flow0 = $T.createFrom().item(__armInput)",
                RuntimeSymbols.UNI, inputType, RuntimeSymbols.UNI);
            for (int stepIdx = 0; stepIdx < arm.steps().size(); stepIdx++) {
                Map<String, Object> armStep = arm.steps().get(stepIdx);
                String stepKind = String.valueOf(armStep.getOrDefault("kind", "internal")).toLowerCase(Locale.ROOT);
                String prevFlow = "flow" + stepIdx;
                String nextFlow = "flow" + (stepIdx + 1);
                if ("expression".equals(stepKind) && armStep.get("inlineExpression") instanceof Map<?, ?> exprMap) {
                    InlineStepContract exprContract = PureExprCanonicalizer.fromStepMap(exprMap);
                    ClassName stageOut = emitter.resolveJavaClass(exprContract.outputTypeName());
                    Map<String, String> env = Map.of(exprContract.inputParam(), exprContract.inputTypeName());
                    if (exprContract.kind() == InlineStepKind.GUARD) {
                        var reject = exprContract.rejectSpec().orElseThrow();
                        CodeBlock pred = emitter.emitAs(exprContract.body(), env, "bool");
                        CodeBlock reason = emitter.emitAs(reject.reason(), env, "string");
                        armMethod.addStatement(
                            "$T<$T> $L = $L.onItem().transformToUni($L -> !($L) ? $T.createFrom().failure(new $T($S + \": \" + $L)) : $T.createFrom().item($L))",
                            RuntimeSymbols.UNI, stageOut, nextFlow, prevFlow, exprContract.inputParam(),
                            pred, RuntimeSymbols.UNI, NON_RETRYABLE, reject.code(), reason,
                            RuntimeSymbols.UNI, exprContract.inputParam());
                    } else {
                        CodeBlock exprCode = emitter.emitAs(exprContract.body(), env, exprContract.outputTypeName());
                        armMethod.addStatement("$T<$T> $L = $L.onItem().transform($L -> $L)",
                            RuntimeSymbols.UNI, stageOut, nextFlow, prevFlow, exprContract.inputParam(), exprCode);
                    }
                } else {
                    String stageOutName = String.valueOf(armStep.getOrDefault("output", arm.outputTypeName()));
                    ClassName stageOut = emitter.resolveJavaClass(stageOutName);
                    boolean query = "query".equals(stepKind);
                    ClassName beanClass;
                    if (query) {
                        int stageIndex = stepIdx;
                        PipelineStepModel queryModel = model.parallelQueries().stream()
                            .filter(stage -> stage.armName().equals(arm.armName()) && stage.stageIndex() == stageIndex)
                            .findFirst().orElseThrow(() -> new IllegalStateException(
                                "Missing Query model for parallel arm '" + arm.armName() + "', stage " + stageIndex))
                            .query();
                        beanClass = ClassName.bestGuess(ClientStepClassNames.className(queryModel, PipelineTransport.LOCAL));
                    } else {
                        String serviceClass = armStep.get("service") instanceof String s && !s.isBlank()
                            ? s.trim()
                            : ctx.pipelineBasePackage() + NamingPolicy.PIPELINE_PACKAGE_SUFFIX + "."
                                + ResourceNameUtils.normalizeBaseName(toPascal(String.valueOf(armStep.get("name")))) + "Step";
                        beanClass = ClassName.bestGuess(serviceClass);
                    }
                    String fieldName = "armBean" + (fieldCounter++);
                    injectedFields.add(FieldSpec.builder(beanClass, fieldName)
                        .addAnnotation(RuntimeSymbols.INJECT)
                        .build());
                    String invokeMethod = query ? "applyOneToOne" : "process";
                    armMethod.addStatement("$T<$T> $L = $L.onItem().transformToUni(v -> $L.$L(v))",
                        RuntimeSymbols.UNI, stageOut, nextFlow, prevFlow, fieldName, invokeMethod);
                }
            }
            armMethod.addStatement("return flow$L", arm.steps().size());
            armHelperMethods.add(armMethod.build());
            armRegistrations.add(CodeBlock.of("new $T<>($S, this::$L)", PARALLEL_ARM, arm.armName(), armMethodName));
        }

        // Build join constructor invocation: new JoinRecord((Out1) results.get("arm1"), ...)
        CodeBlock.Builder joinBuilder = CodeBlock.builder().add("new $T(", outputType);
        for (int i = 0; i < contract.arms().size(); i++) {
            ParallelArmContract arm = contract.arms().get(i);
            if (i > 0) {
                joinBuilder.add(", ");
            }
            joinBuilder.add("($T) results.get($S)", emitter.resolveJavaClass(arm.outputTypeName()), arm.armName());
        }
        joinBuilder.add(")");

        CodeBlock.Builder listBuilder = CodeBlock.builder().add("$T.<$T<$T, ?>>of(\n", List.class, PARALLEL_ARM, inputType);
        for (int i = 0; i < armRegistrations.size(); i++) {
            listBuilder.add("    ").add(armRegistrations.get(i));
            listBuilder.add(i + 1 < armRegistrations.size() ? ",\n" : "\n");
        }
        listBuilder.add(")");

        MethodSpec applyOneToOne = MethodSpec.methodBuilder("applyOneToOne")
            .addAnnotation(Override.class)
            .addModifiers(Modifier.PUBLIC)
            .returns(ParameterizedTypeName.get(RuntimeSymbols.UNI, outputType))
            .addParameter(inputType, "input")
            .addStatement("return $T.combineAll($S, input, $L, results -> $L)",
                PARALLEL_JOIN_SUPPORT,
                toKebab(contract.stepName()),
                listBuilder.build(),
                joinBuilder.build())
            .build();

        TypeSpec.Builder type = TypeSpec.classBuilder(generatedClass.simpleName())
            .addModifiers(Modifier.PUBLIC)
            .addJavadoc("Generated structured parallel fork-join step ({@code $L}, fingerprint {@code $L}).\n",
                contract.stepName(), contract.canonicalFingerprint())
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
            .addFields(injectedFields)
            .addMethod(MethodSpec.constructorBuilder().addModifiers(Modifier.PUBLIC).build())
            .addMethod(applyOneToOne)
            .addMethods(armHelperMethods);

        JavaFile.builder(generatedClass.packageName(), type.build()).build().writeTo(ctx.outputDir());
    }

    private static String sanitizeIdent(String name) {
        return name.replaceAll("[^A-Za-z0-9_]", "_");
    }

    private static String toPascal(String raw) {
        String[] parts = raw.replaceAll("([a-z0-9])([A-Z])", "$1 $2").split("[^A-Za-z0-9]+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (!p.isEmpty()) {
                sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
            }
        }
        return sb.isEmpty() ? "Step" : sb.toString();
    }

    private static String toKebab(String raw) {
        String[] parts = raw.replaceAll("([a-z0-9])([A-Z])", "$1 $2").split("[^A-Za-z0-9]+");
        List<String> words = new ArrayList<>();
        for (String p : parts) {
            if (!p.isEmpty()) {
                words.add(p.toLowerCase(Locale.ROOT));
            }
        }
        return words.isEmpty() ? "parallel" : String.join("-", words);
    }
}
