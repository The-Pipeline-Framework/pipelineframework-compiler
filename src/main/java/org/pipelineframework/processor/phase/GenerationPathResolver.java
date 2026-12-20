package org.pipelineframework.processor.phase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Locale;

import org.pipelineframework.processor.PipelineCompilationContext;
import org.pipelineframework.processor.ir.DeploymentRole;

/**
 * Resolves generation output paths for deployment roles.
 */
public class GenerationPathResolver {

    /**
     * Resolve and ensure existence of the output directory for the given deployment role.
     *
     * @param ctx compilation context containing generated sources root and messager
     * @param role deployment role to resolve
     * @return resolved output directory, or root when role is null, or null when root is null
     */
    public Path resolveRoleOutputDir(PipelineCompilationContext ctx, DeploymentRole role) {
        if (ctx == null) {
            throw new IllegalArgumentException("ctx must not be null");
        }
        Path root = ctx.getGeneratedSourcesRoot();
        if (root == null || role == null) {
            return root;
        }
        String dirName = role.name().toLowerCase(Locale.ROOT).replace('_', '-');
        Path outputDir = root.resolve(dirName);
        try {
            Files.createDirectories(outputDir);
        } catch (IOException e) {
            ctx.getCompilerDiagnostics().error(
                "Failed to create output directory '" + outputDir + "': " + e.getMessage());
            throw new IllegalStateException("Failed to create output directory '" + outputDir + "'", e);
        }
        return outputDir;
    }

    /**
     * Deletes and recreates the generated-sources root used for pipeline-rendered Java artifacts.
     *
     * @param ctx compilation context containing the generated sources root
     */
    public void resetGeneratedSourcesRoot(PipelineCompilationContext ctx) {
        if (ctx == null) {
            throw new IllegalArgumentException("ctx must not be null");
        }
        Path root = ctx.getGeneratedSourcesRoot();
        if (root == null) {
            return;
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        if (isUnsafeResetTarget(ctx, normalizedRoot)) {
            throw new IllegalStateException("Refusing to reset unsafe generated-sources path '" + normalizedRoot + "'");
        }
        try {
            if (containsGeneratedSourcesSegment(normalizedRoot)) {
                deleteRecursively(normalizedRoot);
            } else if (Files.exists(normalizedRoot)) {
                // Custom configured output directory (e.g. Gradle build/generated/tpf):
                // limit cleanup strictly to compiler-owned DeploymentRole subdirectories.
                Path realRoot = realPathOrNormalized(normalizedRoot);
                for (DeploymentRole role : DeploymentRole.values()) {
                    Path roleDir = normalizedRoot.resolve(role.name().toLowerCase(Locale.ROOT).replace('_', '-'));
                    if (Files.exists(roleDir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        if (Files.isSymbolicLink(roleDir) || !realPathOrNormalized(roleDir).startsWith(realRoot)) {
                            throw new IllegalStateException("Refusing to reset symlinked role directory '" + roleDir + "'");
                        }
                        deleteRecursively(roleDir);
                    }
                }
            }
            Files.createDirectories(normalizedRoot);
        } catch (RuntimeException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException ioException) {
                reportResetFailure(ctx, normalizedRoot, ioException);
                throw new IllegalStateException("Failed to reset generated sources root '" + normalizedRoot + "'", ioException);
            }
            throw e;
        } catch (IOException e) {
            reportResetFailure(ctx, normalizedRoot, e);
            throw new IllegalStateException("Failed to reset generated sources root '" + normalizedRoot + "'", e);
        }
    }

    private void deleteRecursively(Path target) throws IOException {
        if (!Files.exists(target)) {
            return;
        }
        try (var stream = Files.walk(target)) {
            stream.sorted(Comparator.reverseOrder())
                .forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException e) {
                        throw new RuntimeException("Failed to delete path: " + path, e);
                    }
                });
        }
    }

    private boolean isUnsafeResetTarget(PipelineCompilationContext ctx, Path normalizedRoot) {
        Path resolvedRoot = realPathOrNormalized(normalizedRoot);
        if (normalizedRoot.getParent() == null || resolvedRoot.getParent() == null) {
            return true;
        }
        String userHome = System.getProperty("user.home");
        if (userHome != null && !userHome.isBlank()) {
            Path resolvedHome = realPathOrNormalized(Path.of(userHome));
            if (resolvedRoot.equals(resolvedHome)) {
                return true;
            }
        }
        Path moduleDir = ctx.getModuleDir();
        if (moduleDir != null && resolvedRoot.equals(realPathOrNormalized(moduleDir))) {
            return true;
        }
        if (containsGeneratedSourcesSegment(normalizedRoot) && containsGeneratedSourcesSegment(resolvedRoot)) {
            return false;
        }
        // Allow explicitly configured custom paths or dedicated non-root paths with at least 2 segments.
        var options = ctx.getCompilerOptions() != null ? ctx.getCompilerOptions().asMap() : java.util.Map.<String, String>of();
        boolean explicitlyConfigured = isNonBlank(options.get("pipeline.generatedSourcesDir"))
            || isNonBlank(options.get("pipeline.generatedSourcesRoot"));
        return !explicitlyConfigured && resolvedRoot.getNameCount() < 2;
    }

    private static Path realPathOrNormalized(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (Files.exists(normalized)) {
            try {
                return normalized.toRealPath();
            } catch (IOException ignored) {
                return normalized;
            }
        }
        Path cursor = normalized;
        java.util.ArrayDeque<Path> suffix = new java.util.ArrayDeque<>();
        while (cursor != null && !Files.exists(cursor)) {
            if (cursor.getFileName() != null) {
                suffix.addFirst(cursor.getFileName());
            }
            cursor = cursor.getParent();
        }
        if (cursor == null) {
            return normalized;
        }
        try {
            Path resolved = cursor.toRealPath();
            for (Path part : suffix) {
                resolved = resolved.resolve(part);
            }
            return resolved.normalize();
        } catch (IOException ignored) {
            return normalized;
        }
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private boolean containsGeneratedSourcesSegment(Path path) {
        for (Path part : path) {
            if (part.toString().startsWith("generated-sources")) {
                return true;
            }
        }
        return false;
    }

    private void reportResetFailure(PipelineCompilationContext ctx, Path root, IOException e) {
        ctx.getCompilerDiagnostics().error(
            "Failed to reset generated sources root '" + root + "': " + e.getMessage());
    }
}
