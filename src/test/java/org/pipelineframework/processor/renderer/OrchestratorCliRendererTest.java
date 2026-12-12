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

package org.pipelineframework.processor.renderer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import javax.annotation.processing.ProcessingEnvironment;

import com.squareup.javapoet.ClassName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.processor.ir.DeploymentRole;
import org.pipelineframework.processor.ir.ExecutionMode;
import org.pipelineframework.processor.ir.GenerationTarget;
import org.pipelineframework.processor.ir.OrchestratorBinding;
import org.pipelineframework.processor.ir.PipelineStepModel;
import org.pipelineframework.processor.ir.StreamingShape;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OrchestratorCliRendererTest {

    @TempDir
    Path tempDir;

    @Test
    void rendersRestCliWithoutGrpcImports() throws IOException {
        String source = renderCli("REST");

        assertTrue(source.contains("RpcMetricsRecorder.recordServerCode(\"OrchestratorService\", \"Run\", statusCode"));
        assertFalse(source.contains("io.grpc."));
        assertFalse(source.contains("RpcMetrics.recordGrpcServer"));
    }

    @Test
    void rendersLocalCliWithoutGrpcImports() throws IOException {
        String source = renderCli("LOCAL");

        assertTrue(source.contains("RpcMetricsRecorder.recordServerCode(\"OrchestratorService\", \"Run\", statusCode"));
        assertFalse(source.contains("io.grpc."));
        assertFalse(source.contains("RpcMetrics.recordGrpcServer"));
    }

    private String renderCli(String transport) throws IOException {
        ProcessingEnvironment processingEnv = mock(ProcessingEnvironment.class);
        when(processingEnv.getFiler()).thenReturn(new TestFiler(tempDir));

        PipelineStepModel model = new PipelineStepModel(
            "OrchestratorService",
            "OrchestratorService",
            "com.example.orchestrator.service",
            ClassName.get("com.example.orchestrator.service", "OrchestratorService"),
            null,
            null,
            StreamingShape.UNARY_UNARY,
            Set.of(GenerationTarget.REST_RESOURCE),
            ExecutionMode.DEFAULT,
            DeploymentRole.ORCHESTRATOR_CLIENT,
            false,
            null
        );
        OrchestratorBinding binding = new OrchestratorBinding(
            model,
            "com.example",
            transport,
            "InputType",
            "OutputType",
            false,
            false,
            "ProcessAlphaService",
            StreamingShape.UNARY_UNARY,
            null,
            null,
            null
        );

        new OrchestratorCliRenderer().render(
            binding,
            Jsr269GenerationContext.create(processingEnv, tempDir, DeploymentRole.ORCHESTRATOR_CLIENT, Set.of(), null, null));

        return Files.readString(tempDir.resolve("com/example/orchestrator/OrchestratorApplication.java"));
    }
}
