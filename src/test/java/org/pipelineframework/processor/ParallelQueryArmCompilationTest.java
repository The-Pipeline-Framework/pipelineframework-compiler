package org.pipelineframework.processor;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class ParallelQueryArmCompilationTest {

    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"local on compute", "rest on function"})
    void compilesParallelQueryClientsAsPartOfTheirJoin(String deployment) throws Exception {
        Path tpl = Files.writeString(directory.resolve("pipeline.tpl"), """
            module com.example.parquery
            app "Parallel observations" via %s
            connector github = fixture.github@1

            record Request
              repo: string
            record Observation
              value: string
            record FilesRequest
              repo: string
            record FileObservation
              path: string
            record Observations
              ci: Observation
              files: FileObservation
              pom: Observation

            pipeline of Observations: main
              parallel Request
                ci: query using github.observe.ci@1 (capture = [repo])
                files:
                  project: FilesRequest (repo = input.repo)
                  query FilesRequest using github.observe.files@1 (capture = [repo])
                pom: query using github.observe.ci@1 (capture = [repo])
              join Observations as "Fetch observations"
            """.formatted(deployment));
        Path manifest = directory.resolve("metadata/META-INF/pipeline/connector-providers.json");
        Files.createDirectories(manifest.getParent());
        Files.writeString(manifest, """
            {"schemaVersion":4,"providers":[{"id":"fixture.github","version":{"major":1,"minor":0},
              "operations":[
                {"id":"observe.ci","kind":"tpf:query","majorVersion":1,"queryCardinality":"ONE_TO_ONE",
                  "typeContract":{"input":"com.example.parquery.domain.Request","output":"com.example.parquery.domain.Observation"}},
                {"id":"observe.files","kind":"tpf:query","majorVersion":1,"queryCardinality":"ONE_TO_ONE",
                  "typeContract":{"input":"com.example.parquery.domain.FilesRequest","output":"com.example.parquery.domain.FileObservation"}}
              ]}]}
            """);
        List<Path> domain = writeSources("application/com/example/parquery/domain", Map.of(
            "Request.java", "package com.example.parquery.domain; public record Request(String repo) {}",
            "Observation.java", "package com.example.parquery.domain; public record Observation(String value) {}",
            "FilesRequest.java", "package com.example.parquery.domain; public record FilesRequest(String repo) {}",
            "FileObservation.java", "package com.example.parquery.domain; public record FileObservation(String path) {}",
            "Observations.java", """
                package com.example.parquery.domain;
                public record Observations(Observation ci, FileObservation files, Observation pom) {}
                """));
        Path classes = Files.createDirectories(directory.resolve("classes"));
        Path generated = Files.createDirectories(directory.resolve("target/generated-sources/pipeline"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var thread = Thread.currentThread();
        var originalLoader = thread.getContextClassLoader();
        URL[] metadata = {directory.resolve("metadata").toUri().toURL()};
        try (var loader = new URLClassLoader(metadata, originalLoader);
             var manager = compiler.getStandardFileManager(diagnostics, null, null)) {
            thread.setContextClassLoader(loader);
            var task = compiler.getTask(null, manager, diagnostics, List.of(
                "-proc:only", "-classpath", System.getProperty("java.class.path"), "-d", classes.toString(),
                "-Apipeline.config=" + tpl, "-Apipeline.module=app", "-Apipeline.moduleDir=" + directory,
                "-Apipeline.generatedSourcesDir=" + generated, "-Apipeline.orchestrator.generate=true"),
                null, manager.getJavaFileObjectsFromPaths(domain));
            task.setProcessors(List.of(new PipelineStepProcessor()));
            assertTrue(task.call(), diagnostics.getDiagnostics().toString());
        } finally {
            thread.setContextClassLoader(originalLoader);
        }

        List<Path> java;
        try (var walk = Files.walk(generated)) {
            java = walk.filter(path -> {
                String filename = path.getFileName().toString();
                return filename.endsWith("ParallelJoinStep.java") || filename.endsWith("QueryClientStep.java");
            }).toList();
        }
        Path join = java.stream().filter(path -> path.getFileName().toString().endsWith("ParallelJoinStep.java"))
            .findFirst().orElseThrow();
        List<Path> clients = java.stream().filter(path -> path.getFileName().toString().endsWith("QueryClientStep.java"))
            .toList();
        assertEquals(3, clients.size(), Files.readString(join));
        for (Path client : clients) {
            assertEquals(join.getParent(), client.getParent());
            assertTrue(Files.readString(client).contains("QueryStepDescriptor.nativeQuery("));
        }
        String clientSources = String.join("\n", Files.readString(clients.get(0)), Files.readString(clients.get(1)),
            Files.readString(clients.get(2)));
        for (String arm : List.of("ci", "files", "pom")) {
            assertTrue(clientSources.contains(".par." + arm + "."), clientSources);
        }
        assertTrue(clientSources.contains("\"observe.ci\""), clientSources);
        assertTrue(clientSources.contains("\"observe.files\""), clientSources);
        assertTrue(clientSources.contains("List.of(\"repo\")"), clientSources);

        var order = JsonParser.parseString(Files.readString(classes.resolve("META-INF/pipeline/order.json")))
            .getAsJsonObject().getAsJsonArray("order");
        assertEquals(1, order.size(), order.toString());
        assertTrue(order.get(0).getAsString().endsWith("ParallelJoinStep"), order.toString());

        var compileSources = new ArrayList<>(java);
        compileSources.addAll(domain);
        compileSources.addAll(runtimeStubs());
        var javaDiagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(javaDiagnostics, null, null)) {
            var task = compiler.getTask(null, manager, javaDiagnostics,
                List.of("-proc:none", "-classpath", System.getProperty("java.class.path"), "-d", classes.toString()),
                null, manager.getJavaFileObjectsFromPaths(compileSources));
            assertTrue(task.call(), javaDiagnostics.getDiagnostics().toString());
        }
    }

    private List<Path> runtimeStubs() throws Exception {
        return writeSources("stubs", Map.ofEntries(
            Map.entry("io/quarkus/arc/Unremovable.java", "package io.quarkus.arc; public @interface Unremovable {}"),
            Map.entry("jakarta/enterprise/context/Dependent.java", "package jakarta.enterprise.context; public @interface Dependent {}"),
            Map.entry("jakarta/inject/Inject.java", "package jakarta.inject; public @interface Inject {}"),
            Map.entry("org/pipelineframework/step/ConfigurableStep.java",
                "package org.pipelineframework.step; public abstract class ConfigurableStep {}"),
            Map.entry("org/pipelineframework/step/StepOneToOne.java", """
                package org.pipelineframework.step;
                public interface StepOneToOne<I, O> { io.smallrye.mutiny.Uni<O> applyOneToOne(I in); }
                """),
            Map.entry("org/pipelineframework/runtime/parallel/ParallelJoinSupport.java", """
                package org.pipelineframework.runtime.parallel;
                import io.smallrye.mutiny.Uni;
                import java.util.List;
                import java.util.Map;
                import java.util.function.Function;
                public final class ParallelJoinSupport {
                    public record ParallelArm<I, O>(String name, Function<I, Uni<O>> executor) {}
                    public static <I, O> Uni<O> combineAll(String id, I input, List<ParallelArm<I, ?>> arms,
                        Function<Map<String, Object>, O> joiner) { throw new UnsupportedOperationException(); }
                }
                """),
            Map.entry("org/pipelineframework/query/QueryStepSupport.java", """
                package org.pipelineframework.query;
                public class QueryStepSupport {
                    public <I, O> io.smallrye.mutiny.Uni<O> queryOneToOne(QueryStepDescriptor d, I in, Class<O> out) {
                        throw new UnsupportedOperationException();
                    }
                }
                """),
            Map.entry("org/pipelineframework/query/NativeQuerySelector.java", """
                package org.pipelineframework.query;
                import org.pipelineframework.connector.*;
                public record NativeQuerySelector(ConnectorBindingName binding, ConnectorOperationIdentity operation,
                    int providerVersion) {}
                """),
            Map.entry("org/pipelineframework/query/ProviderQueryStep.java", """
                package org.pipelineframework.query;
                public interface ProviderQueryStep { QueryCacheRequirements queryCacheRequirements(); }
                """),
            Map.entry("org/pipelineframework/query/QueryCacheRequirements.java", """
                package org.pipelineframework.query;
                import java.time.Duration;
                import java.util.Optional;
                import org.pipelineframework.connector.*;
                public record QueryCacheRequirements(ConnectorOperationIdentity operation, int providerVersion,
                    QueryCapabilities capabilities, Optional<Duration> negativeTtl) {}
                """),
            Map.entry("org/pipelineframework/query/QueryStepDescriptor.java", """
                package org.pipelineframework.query;
                import java.time.Duration;
                import java.util.List;
                import java.util.Map;
                import java.util.Optional;
                import org.pipelineframework.connector.QueryCapabilities;
                public class QueryStepDescriptor {
                    public static QueryStepDescriptor nativeQuery(String id, String input, String output,
                        String shape, NativeQuerySelector selector, Map<String, Object> config, List<String> capture,
                        QueryCapabilities capabilities, Optional<Duration> negativeTtl) {
                        throw new UnsupportedOperationException();
                    }
                }
                """)));
    }

    @org.junit.jupiter.api.Test
    void rejectsNestedPipelineInsideParallelArmWithClearDiagnostic() throws Exception {
        Path tpl = Files.writeString(directory.resolve("pipeline.tpl"), """
            module com.example.parnested
            app "Parallel nested" via local on compute

            record Request
              value: string
            record BranchOut
              value: string
            record Joined
              left: BranchOut
              right: BranchOut

            pipeline of BranchOut: run-branch
              step Request as "Compute branch"

            pipeline of Joined: main
              parallel Request
                left: pipeline using run-branch
                right: pipeline using run-branch
              join Joined as "Join branches"
            """);
        List<Path> domain = writeSources("application/com/example/parnested/domain", Map.of(
            "Request.java", "package com.example.parnested.domain; public record Request(String value) {}",
            "BranchOut.java", "package com.example.parnested.domain; public record BranchOut(String value) {}",
            "Joined.java", "package com.example.parnested.domain; public record Joined(BranchOut left, BranchOut right) {}"));
        Path classes = Files.createDirectories(directory.resolve("classes"));
        Path generated = Files.createDirectories(directory.resolve("target/generated-sources/pipeline"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null)) {
            var task = compiler.getTask(null, manager, diagnostics, List.of(
                "-proc:only", "-classpath", System.getProperty("java.class.path"), "-d", classes.toString(),
                "-Apipeline.config=" + tpl, "-Apipeline.module=app", "-Apipeline.moduleDir=" + directory,
                "-Apipeline.generatedSourcesDir=" + generated, "-Apipeline.orchestrator.generate=true"),
                null, manager.getJavaFileObjectsFromPaths(domain));
            task.setProcessors(List.of(new PipelineStepProcessor()));
            assertFalse(task.call(), "Expected nested pipeline inside parallel arm to fail fast during discovery");
        }
        String messages = diagnostics.getDiagnostics().toString();
        assertTrue(messages.contains("run-branch"), messages);
        assertTrue(messages.contains("parallel arm"), messages);
        assertTrue(messages.contains("inline"), messages);
    }

    private List<Path> writeSources(String root, Map<String, String> sources) throws Exception {
        List<Path> files = new ArrayList<>();
        for (var entry : sources.entrySet()) {
            Path path = directory.resolve(root).resolve(entry.getKey());
            Files.createDirectories(path.getParent());
            files.add(Files.writeString(path, entry.getValue()));
        }
        return files;
    }
}
