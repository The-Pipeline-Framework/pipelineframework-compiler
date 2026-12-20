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

package org.pipelineframework.proto;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.pipelineframework.config.pipeline.PipelineYamlConfigLocator;
import org.pipelineframework.config.template.*;
import org.pipelineframework.processor.block.BlockDefinitionImporter;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Generates the Java target for a resolved version 3 template.
 *
 * <p>This is deliberately independent of {@link PipelineProtoGenerator}. A build may invoke the
 * proto and Java generators in the same {@code generate-sources} lifecycle, but neither target
 * renderer owns the other.</p>
 */
public final class PipelineJavaDomainGenerator {
    private static final ObjectMapper IDL_MAPPER = JsonMapper.builder()
        .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .build();
    private final PipelineGenerationPlanner planner = new PipelineGenerationPlanner();

    /** Command-line entry point used by build integrations. */
    public static void main(String[] args) {
        Arguments arguments = Arguments.parse(args);
        new PipelineJavaDomainGenerator().generate(
            arguments.moduleDir().orElse(Path.of("")), arguments.configPath(), arguments.outputDir());
    }

    /** Generate domain records, wrappers, unions, and adapters from explicit optional build arguments. */
    public void generate(Path moduleDir, Optional<Path> configPath, Optional<Path> outputDir) {
        Path resolvedModuleDir = java.util.Objects.requireNonNull(moduleDir, "moduleDir must not be null");
        Path resolvedConfig = resolveConfigPath(resolvedModuleDir, configPath).toAbsolutePath().normalize();
        Path resolvedOutput = outputDir.orElseGet(() ->
            resolvedModuleDir.resolve("target").resolve("generated-sources").resolve("pipeline-domain"));
        PipelineTemplateConfig config = new PipelineTemplateConfigLoader().load(resolvedConfig,
            new BlockDefinitionImporter(PipelineJavaDomainGenerator.class.getClassLoader())::importForGeneration);
        if (config.dialect() != PipelineTemplateDialect.V3) {
            throw new IllegalStateException("Java domain generation requires version: 3.");
        }
        Path statePath = resolveIdlStatePath(resolvedConfig);
        if (!Files.exists(statePath)) {
            throw new IllegalStateException("Version 3 Java domain generation requires committed IDL state: " + statePath);
        }
        PipelineIdlSnapshot baseline = readState(statePath);
        PipelineIdlSnapshot state = new PipelineIdlStateResolver().resolve(config, baseline, false).state();
        generate(resolvedOutput, planner.plan(config, state));
    }

    private static final String OWNERSHIP_MANIFEST = ".tpf-java-domain.manifest";
    private static final java.util.Set<String> DEDICATED_DOMAIN_DIR_NAMES = java.util.Set.of(
        "pipeline-domain", "generated-domain");

    void generate(Path outputDirectory, PipelineGenerationPlan plan) {
        Path resolvedOutputDirectory = java.util.Objects.requireNonNull(outputDirectory, "outputDirectory");
        PipelineGenerationPlan resolvedPlan = java.util.Objects.requireNonNull(plan, "plan");
        PipelineJavaDomainRenderer renderer = new PipelineJavaDomainRenderer();
        List<PipelineJavaDomainRenderer.RenderedSource> renderedSources = renderer.render(resolvedPlan);
        java.util.Set<Path> currentRelativePaths = renderedSources.stream()
            .map(source -> source.relativePath().normalize())
            .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        removeStaleJavaSources(resolvedOutputDirectory, resolvedPlan.basePackage() + ".domain", currentRelativePaths);
        List<Path> newlyCreated = new java.util.ArrayList<>();
        try {
            for (PipelineJavaDomainRenderer.RenderedSource source : renderedSources) {
                Path outputPath = resolvedOutputDirectory.resolve(source.relativePath());
                boolean existedBefore = Files.exists(outputPath);
                Files.createDirectories(outputPath.getParent());
                Files.writeString(outputPath, source.content());
                if (!existedBefore) {
                    newlyCreated.add(outputPath);
                }
            }
            writeOwnershipManifest(resolvedOutputDirectory, currentRelativePaths);
        } catch (IOException | RuntimeException e) {
            for (Path created : newlyCreated) {
                try {
                    Files.deleteIfExists(created);
                } catch (IOException ignored) {
                }
            }
            if (e instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Unable to write generated Java domain sources in " + resolvedOutputDirectory, e);
        }
    }

    private Path resolveConfigPath(Path moduleDir, Optional<Path> explicit) {
        return explicit.orElseGet(() -> new PipelineYamlConfigLocator().locate(moduleDir)
            .orElseThrow(() -> new IllegalStateException("Pipeline template config not found under " + moduleDir)));
    }

    private PipelineIdlSnapshot readState(Path statePath) {
        try {
            return IDL_MAPPER.readValue(statePath.toFile(), PipelineIdlSnapshot.class);
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to read committed IDL state: " + statePath, e);
        }
    }

    private Path resolveIdlStatePath(Path configPath) {
        String configFileName = configPath.getFileName().toString();
        String stateFileName = stateFileName(configFileName);
        return configPath.getParent().resolve(stateFileName);
    }

    private void removeStaleJavaSources(Path outputDirectory, String domainPackage, java.util.Set<Path> currentRelativePaths) {
        if (!Files.isDirectory(outputDirectory)) {
            return;
        }
        Path manifestPath = outputDirectory.resolve(OWNERSHIP_MANIFEST);
        if (Files.isRegularFile(manifestPath)) {
            try {
                Path realRoot = outputDirectory.toRealPath();
                for (String line : Files.readAllLines(manifestPath)) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    Path relative = Path.of(trimmed).normalize();
                    if (relative.isAbsolute() || relative.startsWith("..") || currentRelativePaths.contains(relative)) {
                        continue;
                    }
                    Path candidate = realRoot.resolve(relative).normalize();
                    if (!Files.exists(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    if (Files.isSymbolicLink(candidate)) {
                        continue;
                    }
                    Path realParent = candidate.getParent() != null ? candidate.getParent().toRealPath() : realRoot;
                    if (realParent.startsWith(realRoot)) {
                        Files.deleteIfExists(candidate);
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException("Unable to remove stale generated Java domain sources from " + outputDirectory, e);
            }
            return;
        }
        // Without a prior ownership manifest, only clean the entire output directory when its name is
        // explicitly dedicated to pipeline domain sources; otherwise restrict cleanup strictly to the
        // generator's own domain package directory so sibling generators (protobuf, annotations, MapStruct)
        // are never deleted.
        Path dirName = outputDirectory.toAbsolutePath().normalize().getFileName();
        boolean dedicatedDomainDir = dirName != null && DEDICATED_DOMAIN_DIR_NAMES.contains(dirName.toString());
        Path cleanupRoot = dedicatedDomainDir
            ? outputDirectory
            : outputDirectory.resolve(domainPackage.replace('.', '/'));
        if (!Files.exists(cleanupRoot, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            || Files.isSymbolicLink(cleanupRoot)
            || !Files.isDirectory(cleanupRoot)) {
            return;
        }
        try {
            Path realRoot = outputDirectory.toRealPath();
            Path realCleanupRoot = cleanupRoot.toRealPath();
            if (!realCleanupRoot.startsWith(realRoot)) {
                throw new IllegalStateException("Refusing to clean domain directory outside output root: " + cleanupRoot);
            }
            try (Stream<Path> paths = Files.walk(realCleanupRoot)) {
                List<Path> staleSources = paths
                    .filter(path -> !Files.isSymbolicLink(path))
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".java"))
                    .toList();
                for (Path staleSource : staleSources) {
                    Files.delete(staleSource);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Unable to remove stale generated Java domain sources from " + outputDirectory, e);
        }
    }

    private void writeOwnershipManifest(Path outputDirectory, java.util.Set<Path> currentRelativePaths) {
        Path tempManifest = null;
        try {
            Files.createDirectories(outputDirectory);
            List<String> lines = currentRelativePaths.stream()
                .map(path -> path.toString().replace('\\', '/'))
                .sorted()
                .toList();
            Path target = outputDirectory.resolve(OWNERSHIP_MANIFEST);
            tempManifest = Files.createTempFile(outputDirectory, ".tpf-java-domain-", ".manifest.tmp");
            Files.write(tempManifest, lines);
            try {
                Files.move(tempManifest, target,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException fallback) {
                Files.move(tempManifest, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            tempManifest = null;
        } catch (IOException e) {
            throw new IllegalStateException("Unable to write Java domain ownership manifest in " + outputDirectory, e);
        } finally {
            if (tempManifest != null) {
                try {
                    Files.deleteIfExists(tempManifest);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String stateFileName(String configFileName) {
        if (configFileName.endsWith(".tpl")) {
            return configFileName.substring(0, configFileName.length() - ".tpl".length()) + ".idl.json";
        }
        if (configFileName.endsWith(".yaml")) {
            return configFileName.substring(0, configFileName.length() - ".yaml".length()) + ".idl.json";
        }
        if (configFileName.endsWith(".yml")) {
            return configFileName.substring(0, configFileName.length() - ".yml".length()) + ".idl.json";
        }
        return "pipeline.idl.json";
    }

    private record Arguments(Optional<Path> moduleDir, Optional<Path> configPath, Optional<Path> outputDir) {
        private static Arguments parse(String[] args) {
            Optional<Path> moduleDir = Optional.empty();
            Optional<Path> configPath = Optional.empty();
            Optional<Path> outputDir = Optional.empty();
            for (String argument : args) {
                if (argument == null || argument.isBlank()) {
                    continue;
                }
                if (argument.startsWith("--module-dir=")) {
                    moduleDir = Optional.of(Path.of(argument.substring("--module-dir=".length())));
                } else if (argument.startsWith("--config=")) {
                    configPath = Optional.of(Path.of(argument.substring("--config=".length())));
                } else if (argument.startsWith("--output-dir=")) {
                    outputDir = Optional.of(Path.of(argument.substring("--output-dir=".length())));
                } else {
                    throw new IllegalArgumentException("Unsupported version 3 Java domain generator argument: " + argument);
                }
            }
            return new Arguments(moduleDir, configPath, outputDir);
        }
    }
}
