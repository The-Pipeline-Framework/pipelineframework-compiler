package org.pipelineframework.processor.renderer;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import javax.lang.model.element.Modifier;

import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.CodeBlock;
import com.squareup.javapoet.FieldSpec;
import com.squareup.javapoet.JavaFile;
import com.squareup.javapoet.MethodSpec;
import com.squareup.javapoet.ParameterizedTypeName;
import com.squareup.javapoet.TypeName;
import com.squareup.javapoet.TypeSpec;
import org.pipelineframework.config.boundary.PipelineEventInputConfig;
import org.pipelineframework.config.pipeline.PipelineYamlConnectorBinding;
import org.pipelineframework.processor.ir.OrchestratorBinding;

/**
 * Generates a CDI {@code InboundEventHandler} binding one release-pinned inbound event trigger
 * (AsyncAPI {@code action: receive} or OpenAPI 3.1 {@code webhook}) to {@code PipelineExecutionService}.
 */
public class InboundEventHandlerRenderer {

    public ClassName render(
        OrchestratorBinding binding,
        PipelineEventInputConfig eventConfig,
        PipelineYamlConnectorBinding connectorBinding,
        TypeName canonicalInputType,
        GenerationContext ctx
    ) throws IOException {
        Objects.requireNonNull(binding, "orchestrator binding");
        return render(binding.basePackage(), eventConfig, connectorBinding, canonicalInputType, ctx);
    }

    public ClassName render(
        String basePackage,
        PipelineEventInputConfig eventConfig,
        PipelineYamlConnectorBinding connectorBinding,
        TypeName canonicalInputType,
        GenerationContext ctx
    ) throws IOException {
        Objects.requireNonNull(basePackage, "basePackage");
        Objects.requireNonNull(eventConfig, "eventConfig");
        Objects.requireNonNull(connectorBinding, "connectorBinding");
        Objects.requireNonNull(canonicalInputType, "canonicalInputType");
        Objects.requireNonNull(ctx, "generation context");

        ClassName generatedType = ClassName.get(
            basePackage + ".orchestrator.service", "PipelineInboundEventHandler");
        ClassName handlerInterface = ClassName.get("org.pipelineframework.event", "InboundEventHandler");
        ClassName selectionType = ClassName.get("org.pipelineframework.event", "InboundEventSelection");
        ClassName bindingNameType = ClassName.get("org.pipelineframework.connector", "ConnectorBindingName");
        ClassName eventIdentityType = ClassName.get("org.pipelineframework.connector", "ConnectorInboundEventIdentity");
        ClassName providerIdType = ClassName.get("org.pipelineframework.connector", "ConnectorProviderId");
        ClassName executionServiceType = ClassName.get("org.pipelineframework", "PipelineExecutionService");
        ClassName acceptedDtoType = ClassName.get("org.pipelineframework.orchestrator.dto", "RunAsyncAcceptedDto");

        CodeBlock extractorArg = eventConfig.idempotencyExtractor()
            .map(value -> CodeBlock.of("$T.of($S)", Optional.class, value))
            .orElseGet(() -> CodeBlock.of("$T.empty()", Optional.class));

        CodeBlock selectionInit = CodeBlock.of(
            "new $T($T.of($S), new $T($T.of($S), $S, $L), $L, $S, $S, $S, $L)",
            selectionType,
            bindingNameType, eventConfig.using(),
            eventIdentityType, providerIdType, connectorBinding.provider(),
            eventConfig.event(), eventConfig.eventVersion(),
            connectorBinding.version(),
            eventConfig.type(),
            canonicalInputType.toString(),
            eventConfig.authenticator(),
            extractorArg);

        TypeSpec type = TypeSpec.classBuilder(generatedType)
            .addModifiers(Modifier.PUBLIC)
            .addAnnotation(ClassName.get("jakarta.enterprise.context", "ApplicationScoped"))
            .addAnnotation(RuntimeSymbols.UNREMOVABLE)
            .addSuperinterface(handlerInterface)
            .addField(FieldSpec.builder(selectionType, "SELECTION", Modifier.PRIVATE, Modifier.STATIC, Modifier.FINAL)
                .initializer(selectionInit)
                .build())
            .addField(FieldSpec.builder(executionServiceType, "pipelineExecutionService", Modifier.PRIVATE)
                .addAnnotation(RuntimeSymbols.INJECT)
                .build())
            .addMethod(MethodSpec.methodBuilder("selection")
                .addAnnotation(Override.class)
                .addModifiers(Modifier.PUBLIC)
                .returns(selectionType)
                .addStatement("return SELECTION")
                .build())
            .addMethod(MethodSpec.methodBuilder("admit")
                .addAnnotation(Override.class)
                .addModifiers(Modifier.PUBLIC)
                .returns(ParameterizedTypeName.get(RuntimeSymbols.UNI, acceptedDtoType))
                .addParameter(Object.class, "canonicalPayload")
                .addParameter(String.class, "tenantId")
                .addParameter(String.class, "idempotencyKey")
                .addStatement("return pipelineExecutionService.executePipelineAsync(canonicalPayload, tenantId, idempotencyKey)")
                .build())
            .build();

        JavaFile.builder(generatedType.packageName(), type)
            .build()
            .writeTo(ctx.outputDir());
        return generatedType;
    }
}
