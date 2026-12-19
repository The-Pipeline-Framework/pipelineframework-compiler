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
    private static final java.util.Set<String> SHARED_ROOT_NAMES = java.util.Set.of(
        "generated-sources", "generated", "target", "build", "src", "java", "main");

    void generate(Path outputDirectory, PipelineGenerationPlan plan) {
        Path resolvedOutputDirectory = java.util.Objects.requireNonNull(outputDirectory, "outputDirectory");
        PipelineGenerationPlan resolvedPlan = java.util.Objects.requireNonNull(plan, "plan");
        PipelineJavaDomainRenderer renderer = new PipelineJavaDomainRenderer();
        List<PipelineJavaDomainRenderer.RenderedSource> renderedSources = renderer.render(resolvedPlan);
        java.util.Set<Path> currentRelativePaths = renderedSources.stream()
            .map(source -> source.relativePath().normalize())
            .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        removeStaleJavaSources(resolvedOutputDirectory, resolvedPlan.basePackage() + ".domain", currentRelativePaths);
        for (PipelineJavaDomainRenderer.RenderedSource source : renderedSources) {
            Path outputPath = resolvedOutputDirectory.resolve(source.relativePath());
            try {
                Files.createDirectories(outputPath.getParent());
                Files.writeString(outputPath, source.content());
            } catch (IOException e) {
                throw new IllegalStateException("Unable to write generated Java domain source: " + outputPath, e);
            }
        }
        writeOwnershipManifest(resolvedOutputDirectory, currentRelativePaths);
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
                Path normalizedRoot = outputDirectory.toAbsolutePath().normalize();
                for (String line : Files.readAllLines(manifestPath)) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    Path relative = Path.of(trimmed).normalize();
                    if (relative.isAbsolute() || relative.startsWith("..") || currentRelativePaths.contains(relative)) {
                        continue;
                    }
                    Path candidate = normalizedRoot.resolve(relative).normalize();
                    if (candidate.startsWith(normalizedRoot)) {
                        Files.deleteIfExists(candidate);
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException("Unable to remove stale generated Java domain sources from " + outputDirectory, e);
            }
            return;
        }
        // Without a prior ownership manifest: if outputDirectory is a shared root (e.g. target/generated-sources),
        // restrict cleanup strictly to the generator's own domain package directory so sibling generators
        // (protobuf, MapStruct, annotation processors) are never deleted.
        Path dirName = outputDirectory.toAbsolutePath().normalize().getFileName();
        boolean sharedRoot = dirName != null && SHARED_ROOT_NAMES.contains(dirName.toString());
        Path cleanupRoot = sharedRoot
            ? outputDirectory.resolve(domainPackage.replace('.', '/'))
            : outputDirectory;
        if (!Files.isDirectory(cleanupRoot)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(cleanupRoot)) {
            List<Path> staleSources = paths
                .filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().endsWith(".java"))
                .toList();
            for (Path staleSource : staleSources) {
                Files.delete(staleSource);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Unable to remove stale generated Java domain sources from " + outputDirectory, e);
        }
    }

    private void writeOwnershipManifest(Path outputDirectory, java.util.Set<Path> currentRelativePaths) {
        try {
            Files.createDirectories(outputDirectory);
            List<String> lines = currentRelativePaths.stream()
                .map(path -> path.toString().replace('\\', '/'))
                .sorted()
                .toList();
            Files.write(outputDirectory.resolve(OWNERSHIP_MANIFEST), lines);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to write Java domain ownership manifest in " + outputDirectory, e);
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
