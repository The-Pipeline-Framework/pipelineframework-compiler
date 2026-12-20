package org.pipelineframework.processor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.annotation.processing.ProcessingEnvironment;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;
import com.squareup.javapoet.ClassName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.config.template.PipelineFieldNullability;
import org.pipelineframework.config.template.PipelineFieldPresence;
import org.pipelineframework.config.template.PipelineTemplateConfig;
import org.pipelineframework.config.template.PipelineTemplateConfigLoader;
import org.pipelineframework.config.template.PipelineIdlSnapshot;
import org.pipelineframework.processor.composition.PipelineReference;
import org.pipelineframework.processor.ir.DeploymentRole;
import org.pipelineframework.processor.ir.ExecutionMode;
import org.pipelineframework.processor.ir.GenerationTarget;
import org.pipelineframework.processor.ir.GrpcBinding;
import org.pipelineframework.processor.ir.OrchestratorBinding;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.RestBinding;
import org.pipelineframework.processor.ir.StreamingShape;
import org.pipelineframework.processor.ir.TypeMapping;
import org.pipelineframework.processor.phase.GenerationPathResolver;
import org.pipelineframework.processor.renderer.AzureFunctionsHandlerRenderer;
import org.pipelineframework.processor.renderer.AzureOrchestratorRenderer;
import org.pipelineframework.processor.renderer.ClientStepRenderer;
import org.pipelineframework.processor.renderer.GcpOrchestratorRenderer;
import org.pipelineframework.processor.renderer.GoogleCloudFunctionsHandlerRenderer;
import org.pipelineframework.processor.renderer.Jsr269GenerationContext;
import org.pipelineframework.processor.util.GrpcJavaTypeResolver;
import org.pipelineframework.proto.PipelineJavaDomainGenerator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Regression tests for Apex P1 compiler hardening fixes. */
class ApexP1CompilerHardeningTest {

    @TempDir
    Path tempDir;

    @Test
    void gcpAndAzureFunctionHandlersCompileCleanly() throws Exception {
        ProcessingEnvironment env = mock(ProcessingEnvironment.class);
        PipelineStepModel model = new PipelineStepModel.Builder()
            .serviceName("ProcessOrderService")
            .generatedName("ProcessOrderService")
            .servicePackage("com.example")
            .serviceClassName(ClassName.get("com.example", "ProcessOrderService"))
            .inputMapping(new TypeMapping(ClassName.get("com.example.domain", "Order"), null, false))
            .outputMapping(new TypeMapping(ClassName.get("com.example.domain", "Receipt"), null, false))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .executionMode(ExecutionMode.DEFAULT)
            .enabledTargets(Set.of(GenerationTarget.REST_RESOURCE))
            .build();
        RestBinding binding = new RestBinding(model, null);

        Path gcpOut = tempDir.resolve("gcp");
        new GoogleCloudFunctionsHandlerRenderer().render(
            binding, Jsr269GenerationContext.create(env, gcpOut, DeploymentRole.REST_SERVER, Set.of(), null, null));
        String gcpSource = Files.readString(gcpOut.resolve("com/example/pipeline/ProcessOrderGcpFunction.java"));
        assertTrue(gcpSource.contains("FunctionTransportContext.ATTR_CORRELATION_ID"));
        assertTrue(gcpSource.contains("FunctionTransportContext.ATTR_EXECUTION_ID"));
        assertTrue(gcpSource.contains("public void service(HttpRequest request, HttpResponse response)"));

        Path azureOut = tempDir.resolve("azure");
        new AzureFunctionsHandlerRenderer().render(
            binding, Jsr269GenerationContext.create(env, azureOut, DeploymentRole.REST_SERVER, Set.of(), null, null));
        String azureSource = Files.readString(azureOut.resolve("com/example/pipeline/ProcessOrderAzureFunction.java"));
        assertFalse(azureSource.contains("implements Object"));
        assertFalse(azureSource.contains("@Override"));
        assertTrue(azureSource.contains("context.getInvocationId()"));
    }

    @Test
    void nonAwsOrchestratorHandlersUseProviderNativeApis() throws Exception {
        ProcessingEnvironment env = mock(ProcessingEnvironment.class);
        PipelineStepModel model = new PipelineStepModel.Builder()
            .serviceName("OrchestratorService")
            .generatedName("OrchestratorService")
            .servicePackage("com.example.orchestrator.service")
            .serviceClassName(ClassName.get("com.example.orchestrator.service", "OrchestratorService"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .executionMode(ExecutionMode.DEFAULT)
            .deploymentRole(DeploymentRole.ORCHESTRATOR_CLIENT)
            .enabledTargets(Set.of(GenerationTarget.REST_RESOURCE))
            .build();
        OrchestratorBinding binding = new OrchestratorBinding(
            model, "com.example", "REST", "Order", "Receipt", false, false,
            "ProcessOrderService", StreamingShape.UNARY_UNARY, null, null, null, false);

        Path azureOut = tempDir.resolve("orch-azure");
        new AzureOrchestratorRenderer().render(
            binding, Jsr269GenerationContext.create(env, azureOut, DeploymentRole.REST_SERVER, Set.of(), null, null));
        String azureSource = Files.readString(azureOut.resolve("com/example/orchestrator/service/PipelineRunFunctionHandler.java"));
        assertTrue(azureSource.contains("context.getInvocationId()"));
        assertFalse(azureSource.contains("getAwsRequestId"));
        assertFalse(azureSource.contains("getLogStreamName"));

        Path gcpOut = tempDir.resolve("orch-gcp");
        new GcpOrchestratorRenderer().render(
            binding, Jsr269GenerationContext.create(env, gcpOut, DeploymentRole.REST_SERVER, Set.of(), null, null));
        String gcpSource = Files.readString(gcpOut.resolve("com/example/orchestrator/service/PipelineRunFunctionHandler.java"));
        assertTrue(gcpSource.contains("implements HttpFunction"));
        assertTrue(gcpSource.contains("public void service(HttpRequest request, HttpResponse response)"));
        assertFalse(gcpSource.contains("getAwsRequestId"));
    }

    @Test
    void grpcJavaTypeResolverHandlesNestedMessagesAndCustomOuterClassname() throws Exception {
        for (boolean multipleFiles : List.of(true, false)) {
            DescriptorProtos.FileDescriptorProto proto = DescriptorProtos.FileDescriptorProto.newBuilder()
                .setName("contracts.proto")
                .setPackage("com.example.grpc")
                .setOptions(DescriptorProtos.FileOptions.newBuilder()
                    .setJavaPackage("com.example.grpc")
                    .setJavaOuterClassname("Contracts")
                    .setJavaMultipleFiles(multipleFiles)
                    .build())
                .addMessageType(DescriptorProtos.DescriptorProto.newBuilder()
                    .setName("Envelope")
                    .addNestedType(DescriptorProtos.DescriptorProto.newBuilder().setName("Item"))
                    .addNestedType(DescriptorProtos.DescriptorProto.newBuilder().setName("Result")))
                .addService(DescriptorProtos.ServiceDescriptorProto.newBuilder()
                    .setName("OrderService")
                    .addMethod(DescriptorProtos.MethodDescriptorProto.newBuilder()
                        .setName("remoteProcess")
                        .setInputType(".com.example.grpc.Envelope.Item")
                        .setOutputType(".com.example.grpc.Envelope.Result")))
                .build();
            Descriptors.FileDescriptor fd = Descriptors.FileDescriptor.buildFrom(proto, new Descriptors.FileDescriptor[] {});
            Descriptors.ServiceDescriptor svc = fd.findServiceByName("OrderService");
            PipelineStepModel model = new PipelineStepModel.Builder()
                .serviceName("OrderService")
                .servicePackage("com.example")
                .serviceClassName(ClassName.get("com.example", "OrderService"))
                .inputMapping(new TypeMapping(ClassName.get("com.example.domain", "Item"), null, false))
                .outputMapping(new TypeMapping(ClassName.get("com.example.domain", "Result"), null, false))
                .streamingShape(StreamingShape.UNARY_UNARY)
                .executionMode(ExecutionMode.DEFAULT)
                .enabledTargets(Set.of(GenerationTarget.CLIENT_STEP))
                .build();
            GrpcBinding binding = new GrpcBinding(model, svc, svc.findMethodByName("remoteProcess"));
            GrpcJavaTypeResolver.GrpcJavaTypes types = new GrpcJavaTypeResolver().resolve(binding);

            String expectedInput = multipleFiles
                ? "com.example.grpc.Envelope.Item"
                : "com.example.grpc.Contracts.Envelope.Item";
            assertEquals(expectedInput, types.grpcParameterType().toString());
            assertEquals("com.example.grpc.MutinyOrderServiceGrpc.MutinyOrderServiceStub", types.stub().toString());
            assertEquals("com.example.grpc.MutinyOrderServiceGrpc.OrderServiceImplBase", types.implBase().toString());
        }
    }

    @Test
    void clientStepRendererStripsOnlyTrailingServiceSuffix() throws Exception {
        DescriptorProtos.FileDescriptorProto proto = DescriptorProtos.FileDescriptorProto.newBuilder()
            .setName("ticket.proto")
            .setPackage("com.example.grpc")
            .setOptions(DescriptorProtos.FileOptions.newBuilder().setJavaPackage("com.example.grpc").build())
            .addMessageType(DescriptorProtos.DescriptorProto.newBuilder().setName("Ticket"))
            .addService(DescriptorProtos.ServiceDescriptorProto.newBuilder()
                .setName("ProcessServiceTicketService")
                .addMethod(DescriptorProtos.MethodDescriptorProto.newBuilder()
                    .setName("remoteProcess")
                    .setInputType(".com.example.grpc.Ticket")
                    .setOutputType(".com.example.grpc.Ticket")))
            .build();
        Descriptors.FileDescriptor fd = Descriptors.FileDescriptor.buildFrom(proto, new Descriptors.FileDescriptor[] {});
        Descriptors.ServiceDescriptor svc = fd.findServiceByName("ProcessServiceTicketService");
        PipelineStepModel model = new PipelineStepModel.Builder()
            .serviceName("ProcessServiceTicketService")
            .generatedName("ProcessServiceTicketService")
            .servicePackage("com.example")
            .serviceClassName(ClassName.get("com.example", "ProcessServiceTicketService"))
            .inputMapping(new TypeMapping(ClassName.get("com.example.domain", "Ticket"), null, false))
            .outputMapping(new TypeMapping(ClassName.get("com.example.domain", "Ticket"), null, false))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .executionMode(ExecutionMode.DEFAULT)
            .enabledTargets(Set.of(GenerationTarget.CLIENT_STEP))
            .build();
        GrpcBinding binding = new GrpcBinding(model, svc, svc.findMethodByName("remoteProcess"));
        ProcessingEnvironment env = mock(ProcessingEnvironment.class);

        Path out = tempDir.resolve("client-step");
        new ClientStepRenderer(GenerationTarget.CLIENT_STEP).render(
            binding, Jsr269GenerationContext.create(env, out, DeploymentRole.ORCHESTRATOR_CLIENT, Set.of(), null, null));

        assertTrue(Files.exists(out.resolve("com/example/pipeline/ProcessServiceTicketGrpcClientStep.java")));
        assertFalse(Files.exists(out.resolve("com/example/pipeline/ProcessTicketGrpcClientStep.java")));
    }

    @Test
    void customGeneratedSourcesDirResetsOnlyCompilerOwnedRoleDirs() throws Exception {
        Path customOut = tempDir.resolve("build/generated/tpf");
        Path unrelatedFile = customOut.resolve("custom-other/KeepMe.java");
        Path roleFile = customOut.resolve("orchestrator-client/Stale.java");
        Files.createDirectories(unrelatedFile.getParent());
        Files.createDirectories(roleFile.getParent());
        Files.writeString(unrelatedFile, "class KeepMe {}");
        Files.writeString(roleFile, "class Stale {}");

        PipelineCompilationContext ctx = new PipelineCompilationContext(
            null,
            Jsr269SourceInventory.empty(),
            new PipelineCompilerOptions(Map.of("pipeline.generatedSourcesDir", customOut.toString())),
            (severity, message) -> { });
        ctx.setModuleDir(tempDir);
        ctx.setGeneratedSourcesRoot(customOut);

        new GenerationPathResolver().resetGeneratedSourcesRoot(ctx);

        assertFalse(Files.exists(roleFile));
        assertTrue(Files.exists(unrelatedFile));
    }

    @Test
    void domainGeneratorPreservesSiblingGeneratedSourcesUnderSharedRoot() throws Exception {
        Path moduleDir = tempDir.resolve("shared-root-module");
        Files.createDirectories(moduleDir);
        Path config = moduleDir.resolve("pipeline.tpl");
        Files.writeString(config, """
            module com.example
            app "Shared Root" via grpc on compute

            record Order
              id: string

            pipeline of Order: main
              process Order
            """);
        PipelineTemplateConfig loaded = new PipelineTemplateConfigLoader().load(config);
        Files.writeString(moduleDir.resolve("pipeline.idl.json"),
            new tools.jackson.databind.json.JsonMapper().writeValueAsString(PipelineIdlSnapshot.from(loaded)));

        Path sharedRoot = moduleDir.resolve("target/generated-sources");
        Path siblingProto = sharedRoot.resolve("protobuf/SomeProto.java");
        Files.createDirectories(siblingProto.getParent());
        Files.writeString(siblingProto, "class SomeProto {}");

        new PipelineJavaDomainGenerator().generate(moduleDir, Optional.of(config), Optional.of(sharedRoot));

        assertTrue(Files.exists(siblingProto));
        assertTrue(Files.exists(sharedRoot.resolve("com/example/domain/Order.java")));
    }

    @Test
    void rendererBindingKeyPreservesNamedDefinitionIdentity() {
        PipelineStepModel root = new PipelineStepModel.Builder()
            .serviceName("ProcessValidateService")
            .generatedName("ProcessValidateService")
            .servicePackage("com.example")
            .serviceClassName(ClassName.get("com.example", "ValidateA"))
            .streamingShape(StreamingShape.UNARY_UNARY)
            .executionMode(ExecutionMode.DEFAULT)
            .definition(new PipelineReference("$root"))
            .build();
        PipelineStepModel defA = root.toBuilder().definition(new PipelineReference("billing")).build();
        PipelineStepModel defB = root.toBuilder().definition(new PipelineReference("orders")).build();

        assertEquals("ProcessValidateService", root.rendererBindingKey());
        assertEquals("billing::ProcessValidateService", defA.rendererBindingKey());
        assertEquals("orders::ProcessValidateService", defB.rendererBindingKey());
    }
}
