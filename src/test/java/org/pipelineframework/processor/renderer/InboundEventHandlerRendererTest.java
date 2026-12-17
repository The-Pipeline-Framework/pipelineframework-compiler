package org.pipelineframework.processor.renderer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import com.squareup.javapoet.ClassName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.config.boundary.PipelineEventInputConfig;
import org.pipelineframework.config.pipeline.PipelineYamlConnectorBinding;
import org.pipelineframework.processor.Jsr269CompilerServices;
import org.pipelineframework.processor.PipelineCompilerOptions;
import org.pipelineframework.processor.ir.DeploymentRole;
import org.pipelineframework.processor.ir.OrchestratorBinding;
import org.pipelineframework.processor.ir.StreamingShape;

class InboundEventHandlerRendererTest {

    @TempDir
    Path tempDir;

    @Test
    void rendersApplicationScopedInboundEventHandlerDelegatingToPipelineExecutionService() throws Exception {
        var renderer = new InboundEventHandlerRenderer();
        var binding = new OrchestratorBinding(
            null, "com.acme.orders", "REST", "OrderCreated", "OrderOutcome",
            false, false, "ProcessOrderService", StreamingShape.UNARY_UNARY,
            null, null, null);
        var eventConfig = new PipelineEventInputConfig(
            "orders", "order.created", 1, "OrderCreated",
            "com.acme.orders.OrderWebhookAuthenticator",
            Optional.of("com.acme.orders.OrderIdempotencyExtractor"));
        var connectorBinding = new PipelineYamlConnectorBinding("orders", "asyncapi.client", 1, Map.of());
        var ctx = new GenerationContext(
            Jsr269CompilerServices.empty(),
            new PipelineCompilerOptions(Map.of()),
            (severity, message) -> { },
            tempDir,
            DeploymentRole.PIPELINE_SERVER,
            Set.of(),
            null,
            null);

        ClassName generated = renderer.render(
            binding, eventConfig, connectorBinding, ClassName.get("com.acme.orders.domain", "OrderCreated"), ctx);
        assertEquals("com.acme.orders.orchestrator.service.PipelineInboundEventHandler", generated.canonicalName());

        Path sourcePath = tempDir.resolve("com/acme/orders/orchestrator/service/PipelineInboundEventHandler.java");
        String source = Files.readString(sourcePath);
        assertTrue(source.contains("implements InboundEventHandler"));
        assertTrue(source.contains("ConnectorBindingName.of(\"orders\")"));
        assertTrue(source.contains("ConnectorProviderId.of(\"asyncapi.client\")"));
        assertTrue(source.contains("\"order.created\", 1"));
        assertTrue(source.contains("\"com.acme.orders.OrderWebhookAuthenticator\""));
        assertTrue(source.contains("Optional.of(\"com.acme.orders.OrderIdempotencyExtractor\")"));
        assertTrue(source.contains("pipelineExecutionService.executePipelineAsync(canonicalPayload, tenantId, idempotencyKey)"));
    }
}
