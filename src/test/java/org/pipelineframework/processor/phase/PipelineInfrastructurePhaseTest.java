package org.pipelineframework.processor.phase;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import javax.annotation.processing.ProcessingEnvironment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.processor.Jsr269SourceInventory;
import org.pipelineframework.processor.PipelineCompilationContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests for the PipelineInfrastructurePhase.
 */
public class PipelineInfrastructurePhaseTest {

    @Test
    public void testPipelineInfrastructurePhaseCreation() {
        PipelineInfrastructurePhase phase = new PipelineInfrastructurePhase();
        
        assertNotNull(phase);
        assertEquals("Pipeline Infrastructure Phase", phase.name());
    }

    @Test
    void preservesDiscoveredOutputRootAndModuleDirectory(@TempDir Path moduleDir) throws Exception {
        var processingEnv = mock(ProcessingEnvironment.class);
        when(processingEnv.getOptions()).thenReturn(Map.of("pipeline.moduleDir", moduleDir.toString()));
        var context = new PipelineCompilationContext(processingEnv, Jsr269SourceInventory.empty());
        var generatedSources = new DiscoveryPathResolver().resolveGeneratedSourcesRoot(processingEnv.getOptions());
        context.setGeneratedSourcesRoot(generatedSources);
        context.setModuleDir(moduleDir);

        new PipelineInfrastructurePhase().execute(context);

        assertEquals(generatedSources, context.getGeneratedSourcesRoot());
        assertEquals(moduleDir, context.getModuleDir());
        assertTrue(Files.isDirectory(generatedSources.resolve("orchestrator-client")));
    }
}
