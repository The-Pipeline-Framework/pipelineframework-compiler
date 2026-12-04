package org.pipelineframework.processor.renderer;

import java.io.IOException;
import javax.lang.model.element.Modifier;

import com.squareup.javapoet.AnnotationSpec;
import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.FieldSpec;
import com.squareup.javapoet.JavaFile;
import com.squareup.javapoet.MethodSpec;
import com.squareup.javapoet.ParameterizedTypeName;
import com.squareup.javapoet.TypeName;
import com.squareup.javapoet.TypeSpec;
import com.squareup.javapoet.WildcardTypeName;
import org.pipelineframework.parallelism.OrderingRequirement;
import org.pipelineframework.parallelism.ThreadSafety;
import org.pipelineframework.generated.GeneratedTypeNames;
import org.pipelineframework.processor.phase.NamingPolicy;
import org.pipelineframework.processor.ir.GenerationTarget;
import org.pipelineframework.processor.ir.LocalBinding;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.util.GeneratedServiceTypeResolver;

/**
 * Renderer for local/in-process client step implementations.
 */
public class LocalClientStepRenderer implements PipelineRenderer<LocalBinding> {

    /**
     * The generation target produced by this renderer.
     *
     * @return the GenerationTarget that identifies local client step generation
     */
    @Override
    public GenerationTarget target() {
        return GenerationTarget.LOCAL_CLIENT_STEP;
    }

    /**
     * Generates and writes the local client step Java source file for the given binding.
     *
     * Builds a TypeSpec for the client step using the binding and generation context, wraps it
     * in a JavaFile under the binding's service package + pipeline package suffix, and writes
     * the resulting file to the generation output directory.
     *
     * @param binding the LocalBinding describing the step model and target package
     * @param ctx the generation context containing output directory and role information
     * @throws IOException if writing the generated Java file to the output directory fails
     */
    @Override
    public void render(LocalBinding binding, GenerationContext ctx) throws IOException {
        TypeSpec clientStepClass = buildClientStepClass(binding, ctx);
        JavaFile javaFile = JavaFile.builder(
                binding.servicePackage() + NamingPolicy.PIPELINE_PACKAGE_SUFFIX,
                clientStepClass)
            .build();
        javaFile.writeTo(ctx.outputDir());
    }

    /**
     * Builds a TypeSpec for a local client step class based on the provided binding and generation context.
     *
     * The generated class is annotated with lifecycle and parallelism hints, implements the step interface
     * corresponding to the model's streaming shape, conditionally implements cache bypass/target interfaces
     * when the model indicates side effects or unary-unary shape, injects the resolved service type, and
     * adds tracing-enabled RPC wrapper methods that delegate to the service's `process` method.
     *
     * @param binding the local binding containing the pipeline step model and related metadata used to generate the class
     * @param ctx the generation context providing role and output directory information used during generation
     * @return the TypeSpec representing the complete local client step class
     */
    private TypeSpec buildClientStepClass(LocalBinding binding, GenerationContext ctx) {
        PipelineStepModel model = binding.model();
        String clientStepClassName = getClientStepClassName(model);
        org.pipelineframework.processor.ir.DeploymentRole role = ctx.role();

        TypeName inputType = resolveDomainType(model.inboundDomainType());
        TypeName outputType = resolveDomainType(model.outboundDomainType());

        TypeSpec.Builder clientStepBuilder = TypeSpec.classBuilder(clientStepClassName)
            .addModifiers(Modifier.PUBLIC)
            .addAnnotation(AnnotationSpec.builder(ClassName.get("jakarta.enterprise.context", "Dependent"))
                .build())
            .addAnnotation(AnnotationSpec.builder(RuntimeSymbols.UNREMOVABLE)
                .build())
            .addAnnotation(AnnotationSpec.builder(ClassName.get("org.pipelineframework.annotation", "ParallelismHint"))
                .addMember("ordering", "$T.$L",
                    ClassName.get(OrderingRequirement.class),
                    model.orderingRequirement().name())
                .addMember("threadSafety", "$T.$L",
                    ClassName.get(ThreadSafety.class),
                    model.threadSafety().name())
                .build())
            .addAnnotation(AnnotationSpec.builder(ClassName.get("org.pipelineframework.annotation", "GeneratedRole"))
                .addMember("value", "$T.$L",
                    ClassName.get("org.pipelineframework.annotation", "GeneratedRole", "Role"),
                    role.name())
                .build());
        if (model.sideEffect()) {
            clientStepBuilder.addSuperinterface(ClassName.get("org.pipelineframework.cache", "CacheReadBypass"));
            clientStepBuilder.addSuperinterface(RuntimeSymbols.PARALLELISM_HINTS);
        }

        TypeName serviceType = resolveServiceType(model);
        FieldSpec serviceField = FieldSpec.builder(serviceType, "service")
            .addAnnotation(AnnotationSpec.builder(RuntimeSymbols.INJECT)
                .build())
            .build();
        clientStepBuilder.addField(serviceField);
        clientStepBuilder.addMethod(MethodSpec.constructorBuilder()
            .addModifiers(Modifier.PUBLIC)
            .build());
        if (model.sideEffect()) {
            clientStepBuilder.addMethod(MethodSpec.methodBuilder("orderingRequirement")
                .addAnnotation(Override.class)
                .addModifiers(Modifier.PUBLIC)
                .returns(OrderingRequirement.class)
                .beginControlFlow("if (this.service instanceof $T hints)", RuntimeSymbols.PARALLELISM_HINTS)
                .addStatement("return hints.orderingRequirement()")
                .endControlFlow()
                .addStatement("return $T.$L", OrderingRequirement.class, model.orderingRequirement().name())
                .build());
            clientStepBuilder.addMethod(MethodSpec.methodBuilder("threadSafety")
                .addAnnotation(Override.class)
                .addModifiers(Modifier.PUBLIC)
                .returns(ThreadSafety.class)
                .beginControlFlow("if (this.service instanceof $T hints)", RuntimeSymbols.PARALLELISM_HINTS)
                .addStatement("return hints.threadSafety()")
                .endControlFlow()
                .addStatement("return $T.$L", ThreadSafety.class, model.threadSafety().name())
                .build());
        }

        ClassName configurableStep = ClassName.get("org.pipelineframework.step", "ConfigurableStep");
        clientStepBuilder.superclass(configurableStep);

        boolean directStreamSideEffect = model.sideEffect()
            && model.streamingShape() == org.pipelineframework.processor.ir.StreamingShape.UNARY_UNARY
            && model.observationProjection().isEmpty()
            && inputType.equals(outputType);

        ClassName stepInterface;
        switch (model.streamingShape()) {
            case UNARY_UNARY -> {
                clientStepBuilder.addSuperinterface(ClassName.get("org.pipelineframework.cache", "CacheKeyTarget"));
                if (directStreamSideEffect) {
                    clientStepBuilder.addSuperinterface(ParameterizedTypeName.get(
                        RuntimeSymbols.STEP_SIDE_EFFECT, inputType));
                } else {
                    stepInterface = RuntimeSymbols.STEP_ONE_TO_ONE;
                    clientStepBuilder.addSuperinterface(ParameterizedTypeName.get(stepInterface, inputType, outputType));
                }
                MethodSpec cacheKeyTargetMethod = MethodSpec.methodBuilder("cacheKeyTargetType")
                    .addAnnotation(Override.class)
                    .addModifiers(Modifier.PUBLIC)
                    .returns(ParameterizedTypeName.get(ClassName.get(Class.class),
                        WildcardTypeName.subtypeOf(Object.class)))
                    .addStatement("return $T.class", outputType)
                    .build();
                clientStepBuilder.addMethod(cacheKeyTargetMethod);
            }
            case UNARY_STREAMING -> {
                stepInterface = RuntimeSymbols.STEP_ONE_TO_MANY;
                clientStepBuilder.addSuperinterface(ParameterizedTypeName.get(stepInterface, inputType, outputType));
                ClassName pagedOperation = ClassName.get("org.pipelineframework.paging", "PagedSourceOperation");
                ClassName pagedRequest = ClassName.get("org.pipelineframework.paging", "PagedSourceRequest");
                ClassName pagedStream = ClassName.get("org.pipelineframework.paging", "PagedSourceStream");
                clientStepBuilder.addSuperinterface(ParameterizedTypeName.get(pagedOperation, inputType, outputType));
                clientStepBuilder.addMethod(MethodSpec.methodBuilder("openPage")
                    .addAnnotation(Override.class)
                    .addAnnotation(AnnotationSpec.builder(SuppressWarnings.class)
                        .addMember("value", "$S", "unchecked")
                        .build())
                    .addModifiers(Modifier.PUBLIC)
                    .returns(ParameterizedTypeName.get(pagedStream, outputType))
                    .addParameter(ParameterizedTypeName.get(pagedRequest, inputType), "request")
                    .beginControlFlow("if (!$T.class.isInstance(this.service))", pagedOperation)
                    .addStatement("throw new $T($S)", IllegalStateException.class,
                        "Local source does not support paged execution")
                    .endControlFlow()
                    .addStatement("return (($T<$T, $T>) $T.class.cast(this.service)).openPage(request)",
                        pagedOperation, inputType, outputType, pagedOperation)
                    .build());
            }
            case STREAMING_UNARY -> {
                stepInterface = RuntimeSymbols.STEP_MANY_TO_ONE;
                clientStepBuilder.addSuperinterface(ParameterizedTypeName.get(stepInterface, inputType, outputType));
            }
            case STREAMING_STREAMING -> {
                stepInterface = ClassName.get("org.pipelineframework.step", "StepManyToMany");
                clientStepBuilder.addSuperinterface(ParameterizedTypeName.get(stepInterface, inputType, outputType));
            }
            default -> throw new IllegalStateException(
                "Unsupported streaming shape for local client generation: " + model.streamingShape());
        }

        ClassName tracing = ClassName.get("org.pipelineframework.telemetry", "LocalClientTracing");
        String rpcServiceName = model.serviceName();
        String rpcMethodName = "localProcess";

        switch (model.streamingShape()) {
            case UNARY_STREAMING -> {
                MethodSpec applyOneToManyMethod = MethodSpec.methodBuilder("applyOneToMany")
                    .addAnnotation(Override.class)
                    .addModifiers(Modifier.PUBLIC)
                    .returns(ParameterizedTypeName.get(RuntimeSymbols.MULTI, outputType))
                    .addParameter(inputType, "input")
                    .addStatement("return $T.traceMulti($S, $S, this.service.process(input))",
                        tracing, rpcServiceName, rpcMethodName)
                    .build();
                clientStepBuilder.addMethod(applyOneToManyMethod);
            }
            case STREAMING_UNARY -> {
                MethodSpec applyReduceMethod = MethodSpec.methodBuilder("applyReduce")
                    .addAnnotation(Override.class)
                    .addModifiers(Modifier.PUBLIC)
                    .returns(ParameterizedTypeName.get(RuntimeSymbols.UNI, outputType))
                    .addParameter(ParameterizedTypeName.get(RuntimeSymbols.MULTI, inputType), "inputs")
                    .addStatement("return $T.traceUnary($S, $S, this.service.process(inputs))",
                        tracing, rpcServiceName, rpcMethodName)
                    .build();
                clientStepBuilder.addMethod(applyReduceMethod);
            }
            case STREAMING_STREAMING -> {
                MethodSpec applyTransformMethod = MethodSpec.methodBuilder("applyTransform")
                    .addAnnotation(Override.class)
                    .addModifiers(Modifier.PUBLIC)
                    .returns(ParameterizedTypeName.get(RuntimeSymbols.MULTI, outputType))
                    .addParameter(ParameterizedTypeName.get(RuntimeSymbols.MULTI, inputType), "inputs")
                    .addStatement("return $T.traceMulti($S, $S, this.service.process(inputs))",
                        tracing, rpcServiceName, rpcMethodName)
                    .build();
                clientStepBuilder.addMethod(applyTransformMethod);
            }
            case UNARY_UNARY -> {
                var method = MethodSpec.methodBuilder("applyOneToOne")
                    .addAnnotation(Override.class)
                    .addModifiers(Modifier.PUBLIC)
                    .returns(ParameterizedTypeName.get(RuntimeSymbols.UNI, outputType))
                    .addParameter(inputType, "input");
                if (model.observationProjection().flatMap(org.pipelineframework.processor.ir.ObservationProjection::variant).isPresent()) {
                    var projection = model.observationProjection().orElseThrow();
                    method.beginControlFlow("if (input instanceof $T selected)", projection.variantType())
                        .addStatement("return $T.traceUnary($S, $S, this.service.process(selected.$L())).replaceWith(input)",
                            tracing, rpcServiceName, rpcMethodName, projection.accessor())
                        .endControlFlow()
                        .addStatement("return $T.createFrom().item(input)", RuntimeSymbols.UNI);
                } else {
                    method.addStatement("return $T.traceUnary($S, $S, this.service.process(input))",
                        tracing, rpcServiceName, rpcMethodName);
                }
                MethodSpec applyOneToOneMethod = method.build();
                clientStepBuilder.addMethod(applyOneToOneMethod);
                if (directStreamSideEffect) {
                    clientStepBuilder.addMethod(MethodSpec.methodBuilder("supportsStreamExecution")
                        .addAnnotation(Override.class)
                        .addModifiers(Modifier.PUBLIC)
                        .returns(boolean.class)
                        .addStatement("return this.service instanceof $T<?> sideEffect && sideEffect.supportsStreamExecution()",
                            RuntimeSymbols.REACTIVE_STREAM_SIDE_EFFECT_SERVICE)
                        .build());
                    clientStepBuilder.addMethod(MethodSpec.methodBuilder("applyStream")
                        .addAnnotation(Override.class)
                        .addAnnotation(AnnotationSpec.builder(SuppressWarnings.class)
                            .addMember("value", "$S", "unchecked")
                            .build())
                        .addModifiers(Modifier.PUBLIC)
                        .returns(ParameterizedTypeName.get(RuntimeSymbols.MULTI, outputType))
                        .addParameter(ParameterizedTypeName.get(RuntimeSymbols.MULTI, inputType), "inputs")
                        .beginControlFlow("if (this.service instanceof $T<?> sideEffect && sideEffect.supportsStreamExecution())",
                            RuntimeSymbols.REACTIVE_STREAM_SIDE_EFFECT_SERVICE)
                        .addStatement("return $T.traceMulti($S, $S, (($T<$T>) sideEffect).process(inputs))",
                            tracing, rpcServiceName, rpcMethodName, RuntimeSymbols.REACTIVE_STREAM_SIDE_EFFECT_SERVICE, inputType)
                        .endControlFlow()
                        .addStatement("return $T.super.applyStream(inputs)", RuntimeSymbols.STEP_SIDE_EFFECT)
                        .build());
                }
            }
            default -> throw new IllegalStateException(
                "Unsupported streaming shape for local call " + rpcServiceName + "." + rpcMethodName
                    + ": " + model.streamingShape());
        }

        return clientStepBuilder.build();
    }

    /**
     * Builds the generated local client step class name for the given pipeline step model.
     *
     * @param model the pipeline step model whose generatedName() is used as the base
     * @return the class name formed by removing a trailing "Service" from the model's generated name if present, then appending "LocalClientStep"
     */
    private String getClientStepClassName(PipelineStepModel model) {
        String serviceClassName = model.generatedName();
        if (serviceClassName.endsWith("Service")) {
            serviceClassName = serviceClassName.substring(0, serviceClassName.length() - "Service".length());
        }
        return serviceClassName + GeneratedTypeNames.LOCAL_CLIENT_STEP_SUFFIX;
    }

    /**
     * Resolve the service type to use when generating the client step.
     *
     * @param model the pipeline step model describing the step and its service
     * @return `ClassName` for the service in the pipeline package when the step declares side effects; otherwise the service class name declared on the model
     */
    private TypeName resolveServiceType(PipelineStepModel model) {
        return GeneratedServiceTypeResolver.resolveInjectedServiceType(model);
    }

    /**
     * Resolve a domain type, falling back to `ClassName.OBJECT` when no type is provided.
     *
     * @return the provided `TypeName`, or `ClassName.OBJECT` if the argument is `null`
     */
    private TypeName resolveDomainType(TypeName type) {
        return type != null ? type : ClassName.OBJECT;
    }
}
