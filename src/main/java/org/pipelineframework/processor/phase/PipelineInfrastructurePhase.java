package org.pipelineframework.processor.phase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.PipelineCompilationPhase;

/**
 * Resolves filesystem paths and populates the compilation context with infrastructure information.
 * This phase handles all filesystem path resolution without any semantic logic.
 */
public class PipelineInfrastructurePhase implements PipelineCompilationPhase {
    private final DiscoveryPathResolver pathResolver = new DiscoveryPathResolver();

    /**
     * Creates a new PipelineInfrastructurePhase.
     */
    public PipelineInfrastructurePhase() {
    }

    @Override
    public String name() {
        return "Pipeline Infrastructure Phase";
    }

    @Override
    public void execute(PipelineCompilationContext ctx) throws Exception {
        var options = ctx.getCompilerOptions().asMap();
        Path generatedSourcesRoot = Optional.ofNullable(ctx.getGeneratedSourcesRoot())
            .orElseGet(() -> pathResolver.resolveGeneratedSourcesRoot(options));
        ctx.setGeneratedSourcesRoot(generatedSourcesRoot);
        Path moduleDir = Optional.ofNullable(ctx.getModuleDir())
            .orElseGet(() -> pathResolver.resolveModuleDir(options, generatedSourcesRoot));
        ctx.setModuleDir(moduleDir);
        createRoleOutputDirectories(ctx);
    }

    /**
     * Creates the role-specific output directories.
     * 
     * @param ctx the compilation context
     * @throws IOException if directory creation fails
     */
    private void createRoleOutputDirectories(PipelineCompilationContext ctx) throws IOException {
        // This would iterate through all the roles that will be needed and create directories
        // For now, we'll create a basic set of directories based on known roles
        java.util.Set<String> roles = java.util.Set.of(
            "PIPELINE_SERVER", 
            "PLUGIN_SERVER", 
            "ORCHESTRATOR_CLIENT", 
            "PLUGIN_CLIENT", 
            "REST_SERVER"
        );
        
        for (String roleName : roles) {
            String directoryName = roleName.toLowerCase().replace('_', '-');
            Path roleDir = ctx.getGeneratedSourcesRoot().resolve(directoryName);
            Files.createDirectories(roleDir);
        }
    }
}
