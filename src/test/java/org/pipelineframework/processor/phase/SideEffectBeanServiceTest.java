package org.pipelineframework.processor.phase;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.squareup.javapoet.ClassName;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.util.Elements;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.config.template.PipelineTemplateConfig;
import org.pipelineframework.config.template.PipelineTemplateDialect;
import org.pipelineframework.config.template.PipelineTemplateTypeDefinition;
import org.pipelineframework.config.template.PipelineTemplateTypeModel;
import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.ir.DeploymentRole;
import org.pipelineframework.processor.ir.ExecutionMode;
import org.pipelineframework.processor.ir.GrpcBinding;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.StreamingShape;
import org.pipelineframework.processor.ir.TypeMapping;

class SideEffectBeanServiceTest {
    @TempDir
    Path output;

    @Test
    void v3RestCacheBeanObservesCanonicalRecord() throws Exception {
        PipelineCompilationContext context = mock(PipelineCompilationContext.class);
        ProcessingEnvironment environment = mock(ProcessingEnvironment.class);
        when(context.getProcessingEnv()).thenReturn(environment);
        when(environment.getElementUtils()).thenReturn(mock(Elements.class));
        when(context.getGeneratedSourcesRoot()).thenReturn(output);
        PipelineTemplateConfig template = mock(PipelineTemplateConfig.class);
        when(template.dialect()).thenReturn(PipelineTemplateDialect.V3);
        when(template.basePackage()).thenReturn("org.example");
        when(template.typeModel()).thenReturn(new PipelineTemplateTypeModel(Map.of(
            "Document", new PipelineTemplateTypeDefinition.RecordType("Document", List.of()))));
        when(context.getPipelineTemplateConfig()).thenReturn(template);
        ClassName document = ClassName.get("org.example.canonical", "Document");
        PipelineStepModel model = new PipelineStepModel.Builder()
            .serviceName("ObserveCacheDocumentSideEffectService")
            .servicePackage("org.example.service")
            .serviceClassName(ClassName.get("org.pipelineframework.plugin.cache", "CacheService"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .executionMode(ExecutionMode.DEFAULT)
            .sideEffect(true)
            .inputMapping(TypeMapping.canonical(document, "Document"))
            .outputMapping(TypeMapping.canonical(document, "Document"))
            .enabledTargets(Set.of())
            .build();

        new SideEffectBeanService(new GenerationPathResolver()).generateSideEffectBean(
            context, model, DeploymentRole.REST_SERVER, DeploymentRole.REST_SERVER, mock(GrpcBinding.class));

        String source = Files.readString(output.resolve(
            "rest-server/org/example/service/pipeline/ObserveCacheDocumentSideEffectService.java"));
        assertTrue(source.contains("extends CacheService<DocumentDto>"));
        assertTrue(source.contains("import org.example.dto.DocumentDto;"));
    }

    @Test
    void v3PersistenceBeanOverridesToPersistenceRepresentationForBatchAndUnaryReuse() throws Exception {
        Path yaml = output.resolve("pipeline-persistence.yaml");
        Files.writeString(yaml, """
            version: 3
            appName: Persistence Side Effect Test
            basePackage: org.example
            transport: LOCAL
            types:
              PaymentRecord:
                fields:
                  - [id, string]
                mappings:
                  persistence:
                    type: org.example.persistence.PaymentRecordEntity
                    mapper: org.example.mapper.PaymentRecordPersistenceMapper
            steps:
              - name: process payment
                service: org.example.service.ProcessPaymentService
                cardinality: ONE_TO_ONE
                input: PaymentRecord
                output: PaymentRecord
            """);
        PipelineCompilationContext context = mock(PipelineCompilationContext.class);
        ProcessingEnvironment environment = mock(ProcessingEnvironment.class);
        Elements elements = mock(Elements.class);
        javax.lang.model.util.Types types = mock(javax.lang.model.util.Types.class);
        javax.lang.model.element.TypeElement domainElement = mock(javax.lang.model.element.TypeElement.class);
        javax.lang.model.element.TypeElement repElement = mock(javax.lang.model.element.TypeElement.class);
        javax.lang.model.element.TypeElement mapperElement = mock(javax.lang.model.element.TypeElement.class);
        javax.lang.model.element.TypeElement mapperContract = mock(javax.lang.model.element.TypeElement.class);
        javax.lang.model.type.TypeMirror domainMirror = mock(javax.lang.model.type.TypeMirror.class);
        javax.lang.model.type.TypeMirror repMirror = mock(javax.lang.model.type.TypeMirror.class);
        javax.lang.model.type.TypeMirror mapperMirror = mock(javax.lang.model.type.TypeMirror.class);
        javax.lang.model.type.DeclaredType expectedContract = mock(javax.lang.model.type.DeclaredType.class);
        when(context.getProcessingEnv()).thenReturn(environment);
        when(environment.getElementUtils()).thenReturn(elements);
        when(environment.getTypeUtils()).thenReturn(types);
        when(elements.getTypeElement("org.example.domain.PaymentRecord")).thenReturn(domainElement);
        when(elements.getTypeElement("org.example.persistence.PaymentRecordEntity")).thenReturn(repElement);
        when(elements.getTypeElement("org.example.mapper.PaymentRecordPersistenceMapper")).thenReturn(mapperElement);
        when(elements.getTypeElement("org.pipelineframework.mapper.Mapper")).thenReturn(mapperContract);
        when(domainElement.asType()).thenReturn(domainMirror);
        when(repElement.asType()).thenReturn(repMirror);
        when(mapperElement.asType()).thenReturn(mapperMirror);
        when(types.getDeclaredType(mapperContract, domainMirror, repMirror)).thenReturn(expectedContract);
        when(types.isAssignable(mapperMirror, expectedContract)).thenReturn(true);
        when(context.getGeneratedSourcesRoot()).thenReturn(output);
        PipelineTemplateConfig template = new org.pipelineframework.config.template.PipelineTemplateConfigLoader().load(yaml);
        when(context.getPipelineTemplateConfig()).thenReturn(template);

        ClassName paymentRecord = ClassName.get("org.example.domain", "PaymentRecord");
        PipelineStepModel model = new PipelineStepModel.Builder()
            .serviceName("ObservePersistencePaymentRecordSideEffectService")
            .servicePackage("org.example.service")
            .serviceClassName(ClassName.get("org.pipelineframework.plugin.persistence", "PersistenceService"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .executionMode(ExecutionMode.DEFAULT)
            .sideEffect(true)
            .inputMapping(TypeMapping.canonical(paymentRecord, "PaymentRecord"))
            .outputMapping(TypeMapping.canonical(paymentRecord, "PaymentRecord"))
            .enabledTargets(Set.of())
            .build();

        new SideEffectBeanService(new GenerationPathResolver()).generateSideEffectBean(
            context, model, DeploymentRole.ORCHESTRATOR_CLIENT, DeploymentRole.ORCHESTRATOR_CLIENT, null);

        String source = Files.readString(output.resolve(
            "orchestrator-client/org/example/service/pipeline/ObservePersistencePaymentRecordSideEffectService.java"));
        assertTrue(source.contains("extends PersistenceService<PaymentRecord>"));
        assertTrue(source.contains("protected Object toPersistenceRepresentation(PaymentRecord item)"));
        assertTrue(source.contains("return representationMapper.toExternal(item);"));
        assertTrue(source.contains("return persistRepresentation(representationMapper.toExternal(item)).replaceWith(item);"));
    }
}
