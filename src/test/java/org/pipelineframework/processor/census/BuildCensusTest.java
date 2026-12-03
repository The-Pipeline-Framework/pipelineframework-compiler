package org.pipelineframework.processor.census;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import com.google.gson.JsonParser;
import com.squareup.javapoet.ClassName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pipelineframework.processor.*;
import org.pipelineframework.processor.ir.*;
import org.pipelineframework.processor.parser.ParsedPipelineDefinitionCatalog;
import org.pipelineframework.processor.composition.*;
import org.pipelineframework.config.CardinalitySemantics;

@org.junit.jupiter.api.parallel.Isolated("Measures synchronous compiler overhead independently of concurrent javac fixtures")
@org.junit.jupiter.api.parallel.Execution(org.junit.jupiter.api.parallel.ExecutionMode.SAME_THREAD)
class BuildCensusTest {
    @TempDir Path temporary;
    private BuildCensusSummary summary() {
        return new BuildCensusSummary(Map.of("pipelines", CountBand.ONE, "steps", CountBand.TWO_TO_FIVE,
                "types", CountBand.UNKNOWN, "blocks", CountBand.ZERO),
                Map.of("nested_invocation", CountBand.ZERO, "one_to_many", CountBand.ZERO, "many_to_one", CountBand.ZERO,
                    "query", CountBand.ONE, "command", CountBand.ZERO, "await", CountBand.ZERO),
                BuildCensusSummary.Transport.REST, BuildCensusSummary.Platform.COMPUTE, BuildCensusSummary.Layout.MODULAR);
    }
    /** Creates a private configuration anchor and retained state directory within the fixture. */
    private BuildCensusHostContext host(CensusConfiguration.Mode mode) throws Exception {
        Path source = temporary.resolve("private-company-pipeline.yaml");
        if (!Files.exists(source)) Files.writeString(source, "secret: never-transmit");
        return new BuildCensusHostContext(source, new CensusConfiguration(mode, temporary.resolve("state"), Optional.of(temporary.resolve("preview.json"))));
    }
    private Clock clock(String date) { return Clock.fixed(Instant.parse(date + "T12:00:00Z"), ZoneOffset.UTC); }
    /** Checks public count boundaries and rejects custom version labels and schema keys. */
    @Test void countBandsAndVersionNormalizationAreBounded() {
        assertEquals(CountBand.UNKNOWN, CountBand.of(-1)); assertEquals(CountBand.ONE, CountBand.of(1));
        assertEquals(CountBand.TWO_TO_FIVE, CountBand.of(5)); assertEquals(CountBand.SIX_TO_TEN, CountBand.of(6));
        assertEquals(CountBand.OVER_HUNDRED, CountBand.of(101));
        assertEquals("26.9.4-dev", CensusEvent.normalizeVersion("26.9.4-SNAPSHOT"));
        assertEquals("unknown", CensusEvent.normalizeVersion("secret-project-release"));
        assertThrows(IllegalArgumentException.class, () -> new BuildCensusSummary(Map.of("private", CountBand.ONE),
                summary().featureCounts(), summary().transport(), summary().platform(), summary().runtimeLayout()));
    }
    /** Checks renewal and configuration-change delivery without rotating retained application IDs. */
    @Test void retainedIdentitySuppressesBuildsButRenewsWeeklyAndOnVersionIndependentConfigurationChanges() throws Exception {
        var host = host(CensusConfiguration.Mode.REPORT); var store = new CensusStateStore(host.configuration().stateDirectory());
        List<String> events = new ArrayList<>(); CensusTransport transport = json -> { events.add(json); return true; };
        store.observe(host, summary(), clock("2026-10-04"), transport);
        store.observe(host, summary(), clock("2026-10-04"), transport);
        store.observe(host, summary(), clock("2026-10-05"), transport); // new ISO week
        store.observe(host, summary(), clock("2026-10-06"), transport);
        assertEquals(2, events.size());
        var first = JsonParser.parseString(events.getFirst()).getAsJsonObject();
        var second = JsonParser.parseString(events.getLast()).getAsJsonObject();
        assertEquals(first.get("installation_id"), second.get("installation_id"));
        assertEquals(first.get("application_instance_id"), second.get("application_instance_id"));
        assertFalse(events.toString().contains("private-company")); assertFalse(events.toString().contains("secret"));
        assertFalse(events.toString().contains("digest"));
        var changed = new BuildCensusSummary(summary().sizes(), summary().featureCounts(), summary().transport(),
                BuildCensusSummary.Platform.FUNCTION, summary().runtimeLayout());
        store.observe(host, changed, clock("2026-10-07"), transport);
        assertEquals(3, events.size());
        assertEquals(first.get("application_instance_id"), JsonParser.parseString(events.getLast()).getAsJsonObject().get("application_instance_id"));
        Files.writeString(temporary.resolve("second.yaml"), "another-secret");
        store.observe(new BuildCensusHostContext(temporary.resolve("second.yaml"), host.configuration()), summary(), clock("2026-10-07"), transport);
        assertNotEquals(first.get("application_instance_id"), JsonParser.parseString(events.getLast()).getAsJsonObject().get("application_instance_id"));
        Files.writeString(temporary.resolve("event.json"), events.getFirst());
    }
    /** Checks that an offline attempt consumes the daily slot and corrupt state prevents delivery. */
    @Test void failedDeliveryIsThrottledAndCorruptStateNeverResetsIdentity() throws Exception {
        var host = host(CensusConfiguration.Mode.REPORT); var store = new CensusStateStore(host.configuration().stateDirectory());
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        CensusTransport failure = json -> { attempts.incrementAndGet(); throw new java.io.IOException("offline"); };
        assertThrows(java.io.IOException.class, () -> store.observe(host, summary(), clock("2026-10-04"), failure));
        store.observe(host, summary(), clock("2026-10-04"), failure); assertEquals(1, attempts.get());
        assertThrows(java.io.IOException.class, () -> store.observe(host, summary(), clock("2026-10-05"), failure));
        Files.writeString(host.configuration().stateDirectory().resolve("state.json"), "corrupt");
        assertThrows(Exception.class, () -> store.observe(host, summary(), clock("2026-10-06"), failure));
        assertEquals(2, attempts.get());
    }

    /** Exercises retries, local deduplication and expiry without allowing javac to call transport. */
    @Test void outboxKeepsOnePendingEventUntilAcknowledgedOrExpired() throws Exception {
        var host = host(CensusConfiguration.Mode.OUTBOX);
        var store = new CensusStateStore(host.configuration().stateDirectory());
        CensusTransport forbidden = ignored -> fail("Compiler staging must not call transport");
        var monday = clock("2026-10-05");
        var tuesday = clock("2026-10-06");
        var wednesday = clock("2026-10-07");
        assertEquals("queued", store.observe(host, summary(), monday, forbidden).reason());
        assertEquals("already_queued_today", store.observe(host, summary(), monday, forbidden).reason());
        var attempts = new ArrayList<String>();
        assertEquals(0, store.drain(monday, json -> { attempts.add(json); return false; }));
        assertEquals(1, store.drain(tuesday, json -> { attempts.add(json); return true; }));
        assertEquals(2, attempts.size());
        assertEquals(attempts.getFirst(), attempts.getLast(), "Retry keeps the exact observation");
        assertEquals("unchanged_this_week", store.observe(host, summary(), tuesday, forbidden).reason());
        var changed = new BuildCensusSummary(summary().sizes(), summary().featureCounts(), summary().transport(),
                BuildCensusSummary.Platform.FUNCTION, summary().runtimeLayout());
        assertEquals("queued", store.observe(host, changed, tuesday, forbidden).reason());
        assertEquals(0, store.drain(clock("2026-10-08"), forbidden), "Expired observations are never sent");
        assertEquals(0, store.drain(wednesday, forbidden), "Expired entries are removed from disk");
    }

    /** A blocked sender must release the state lock and must not clear a replacement observation. */
    @Test void outboxSenderDoesNotLockCompilerOrAcknowledgeReplacement() throws Exception {
        var host = host(CensusConfiguration.Mode.OUTBOX);
        var store = new CensusStateStore(host.configuration().stateDirectory());
        CensusTransport forbidden = ignored -> fail("Compiler staging must not call transport");
        var monday = clock("2026-10-05");
        var tuesday = clock("2026-10-06");
        assertEquals("queued", store.observe(host, summary(), monday, forbidden).reason());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var sender = executor.submit(() -> store.drain(monday, json -> {
                entered.countDown();
                return release.await(5, TimeUnit.SECONDS);
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals("queued", store.observe(host, summary(), tuesday, forbidden).reason());
            } finally {
                release.countDown();
            }
            assertEquals(0, sender.get(5, TimeUnit.SECONDS));
        }
        assertEquals(1, store.drain(tuesday, json -> {
            assertEquals("2026-10-06", JsonParser.parseString(json).getAsJsonObject().get("observed_at").getAsString());
            return true;
        }));
    }

    /** Host mode stages only after collection and never falls back to a compiler disk write. */
    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs({org.junit.jupiter.api.condition.OS.LINUX, org.junit.jupiter.api.condition.OS.MAC})
    void localHostOwnsDurableStagingAndMissingHostDropsHandoff() throws Exception {
        Path project = Files.createDirectory(temporary.resolve("project"));
        Path anchor = Files.writeString(project.resolve("pipeline.yaml"), "private");
        var state = temporary.resolve("unrelated/build/state");
        BuildCensusObservation observation;
        try (var launcher = new LocalCensusBuildHost(state)) {
            var build = new ProcessBuilder();
            launcher.configure(build);
            Path socket = Path.of(build.environment().get("TPF_CENSUS_HOST_SOCKET"));
            var configuration = new CensusConfiguration(CensusConfiguration.Mode.OUTBOX, state, Optional.empty(), Optional.of(socket));
            observation = new BuildCensusObservation(new BuildCensusHostContext(anchor, configuration), summary());
            BuildCensusOutbox.stage(observation);
            assertFalse(Files.exists(state));
            assertEquals(1, launcher.collect());
            assertTrue(Files.isRegularFile(state.resolve("state.json")));
            assertEquals(1, launcher.drain(json -> {
                assertFalse(json.contains(anchor.toString()));
                return true;
            }));
        }
        Path unused = temporary.resolve("unused");
        var missing = new CensusConfiguration(CensusConfiguration.Mode.OUTBOX, unused, Optional.empty(),
                observation.host().configuration().hostSocket());
        BuildCensusOutbox.stage(new BuildCensusObservation(
                new BuildCensusHostContext(anchor, missing), summary()));
        assertFalse(Files.exists(unused));
    }

    /** Keeps compiler versions and output paths local to the handoff and enforces custom output roots. */
    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs({org.junit.jupiter.api.condition.OS.LINUX, org.junit.jupiter.api.condition.OS.MAC})
    void handoffUsesCompilerVersionsAndRejectsCustomOutput() throws Exception {
        Path anchor = host(CensusConfiguration.Mode.OUTBOX).originalConfiguration();
        Path custom = temporary.resolve("arbitrary-output");
        var versions = new CensusArtifactVersions("99.1.2", "98.2.3", 22);
        var handoff = new LocalCensusHandoff(anchor, Set.of(custom), summary(), versions);
        try (var receiver = new LocalCensusBuildHost(custom.resolve("new/state"))) {
            var build = new ProcessBuilder();
            receiver.configure(build);
            handoff.offer(Path.of(build.environment().get("TPF_CENSUS_HOST_SOCKET")));
            assertEquals(0, receiver.collect());
            assertFalse(Files.exists(custom));
        }
        try (var receiver = new LocalCensusBuildHost(temporary.resolve("new/state"))) {
            var build = new ProcessBuilder();
            receiver.configure(build);
            handoff.offer(Path.of(build.environment().get("TPF_CENSUS_HOST_SOCKET")));
            assertEquals(1, receiver.collect());
            assertEquals(1, receiver.drain(json -> {
                var event = JsonParser.parseString(json).getAsJsonObject();
                assertEquals(versions.compiler(), event.get("compiler_version").getAsString());
                assertEquals(versions.contracts(), event.get("contracts_version").getAsString());
                assertEquals(versions.javaMajor(), event.get("java_major").getAsInt());
                assertFalse(json.contains(custom.toString()));
                return true;
            }));
        }
    }

    /** Treats outbox as the Maven default without overriding an author-selected mode. */
    @Test void mavenModePreservesExplicitPreviewAndOff() {
        var environment = Map.of("TPF_CENSUS_MODE", "preview", "TPF_CENSUS_PREVIEW", temporary.resolve("preview.json").toString(),
                "TPF_CENSUS_STATE_PERSISTENT", "true");
        var properties = new Properties();
        properties.setProperty("user.home", temporary.toString());
        assertEquals(CensusConfiguration.Mode.PREVIEW, CensusConfiguration.forMaven(new Properties(), environment, properties).mode());
        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.forMaven(new Properties(),
                Map.of("TPF_CENSUS_MODE", "off"), properties).mode());
        assertEquals(CensusConfiguration.Mode.OUTBOX, CensusConfiguration.forMaven(new Properties(),
                Map.of("TPF_CENSUS_STATE_PERSISTENT", "true"), properties).mode());
    }

    /** Delivers a completed session while the launcher JVM is still alive, as with Maven daemons. */
    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs({org.junit.jupiter.api.condition.OS.LINUX, org.junit.jupiter.api.condition.OS.MAC})
    void senderDoesNotWaitForLauncherJvmExit() throws Exception {
        var host = host(CensusConfiguration.Mode.OUTBOX);
        var state = host.configuration().stateDirectory();
        var store = new CensusStateStore(state);
        assertEquals("queued", store.observe(host, summary(), Clock.systemUTC(), ignored -> fail("Staging sent a request")).reason());
        var received = new CountDownLatch(1);
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/observations", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(204, -1);
                received.countDown();
            }
        });
        server.start();
        try {
            LocalCensusSender.launchForMaven(state, System.getProperty("java.class.path"),
                    java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/observations"));
            assertTrue(received.await(5, TimeUnit.SECONDS));
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline && !JsonParser.parseString(Files.readString(state.resolve("state.json")))
                    .getAsJsonObject().getAsJsonObject("pending").isEmpty()) Thread.sleep(20);
            assertTrue(JsonParser.parseString(Files.readString(state.resolve("state.json")))
                    .getAsJsonObject().getAsJsonObject("pending").isEmpty());
        } finally {
            server.stop(0);
        }
    }
    /** Checks that inspection exposes a candidate locally without sending it or revealing the source path. */
    @Test void previewUsesSamePayloadAndNeverCallsTransport() throws Exception {
        var host = host(CensusConfiguration.Mode.PREVIEW);
        var outcome = new CensusStateStore(host.configuration().stateDirectory()).observe(host, summary(), clock("2026-10-04"),
                json -> { fail("Preview transmitted"); return false; });
        assertEquals("eligible", outcome.reason());
        assertTrue(JsonParser.parseString(outcome.preview().orElseThrow()).getAsJsonObject().has("event"));
        assertFalse(outcome.preview().orElseThrow().contains(host.originalConfiguration().toString()));
    }
    /** Covers malformed opt-outs, disposable hosts, and a disabled submission with no local state. */
    @Test void policyFailsClosedAndDisabledReporterHasNoSideEffects() throws Exception {
        Properties properties = new Properties(); properties.setProperty("user.home", temporary.toString()); properties.setProperty("os.name", "Linux");
        var options = Map.of("tpf.census.mode", "preview", "tpf.census.preview", temporary.resolve("preview.json").toString());
        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.resolve(options, Map.of("TPF_CENSUS_ENABLED", "maybe"), properties).mode());
        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.resolve(options, Map.of("TPF_CENSUS_STATE_DIR", " "), properties).mode());
        var valueless = new HashMap<>(options);
        valueless.put("tpf.census.enabled", null); // javac represents a bare -A option with a null value.
        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.resolve(valueless, Map.of(), properties).mode());

        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.resolve(options, Map.of("CI", "true"), properties).mode());
        var retained = new HashMap<>(Map.of("CI", "true", "TPF_CENSUS_STATE_PERSISTENT", "true",
                "TPF_CENSUS_STATE_DIR", temporary.resolve("retained").toString(), "TPF_CENSUS_ENABLED", "true"));
        var configuration = CensusConfiguration.resolve(options, retained, properties);
        assertEquals(CensusConfiguration.Mode.PREVIEW, configuration.mode());
        assertEquals(temporary.resolve("retained"), configuration.stateDirectory());
        assertEquals(CensusRelease.ENABLED ? CensusConfiguration.Mode.REPORT : CensusConfiguration.Mode.OFF,
                CensusConfiguration.resolve(Map.of(), retained, properties).mode());
        retained.put("TPF_CENSUS_MODE", "preview");
        retained.put("TPF_CENSUS_PREVIEW", temporary.resolve("preview.json").toString());
        assertEquals(configuration, CensusConfiguration.resolve(Map.of(), retained, properties));
        properties.setProperty("tpf.census.enabled", "false");
        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.resolve(options, retained, properties).mode());
        properties.remove("tpf.census.enabled");
        retained.put("TPF_CENSUS_ENABLED", "false");
        var explicitlyEnabled = new HashMap<>(options);
        explicitlyEnabled.put("tpf.census.enabled", "true");
        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.resolve(explicitlyEnabled, retained, properties).mode());
        try (var reporter = new BuildCensusReporter(() -> { fail("Disabled initialized transport"); return json -> false; }, clock("2026-10-04"))) {
            reporter.submit(host(CensusConfiguration.Mode.OFF), summary());
        }
        assertFalse(Files.exists(temporary.resolve("state")));
    }
    /** Holds delivery open to check that submission returns and the worker is a daemon. */
    @Test void workerDoesNotBlockCompilerAndIsDaemonOnly() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        try (var reporter = new BuildCensusReporter(() -> json -> {
            assertTrue(Thread.currentThread().isDaemon()); entered.countDown(); release.await(2, TimeUnit.SECONDS); return false;
        }, clock("2026-10-04"))) {
            var host = host(CensusConfiguration.Mode.REPORT);
            assertTimeout(Duration.ofMillis(50), () -> reporter.submit(host, summary()));
            assertTrue(entered.await(2, TimeUnit.SECONDS)); release.countDown();
        }
    }
    /** Holds the socketless state transaction open while the compiler returns from handoff. */
    @Test void socketlessOutboxWritesOnDaemonWithoutTransport() throws Exception {
        var host = host(CensusConfiguration.Mode.OUTBOX);
        var entered = new CompletableFuture<Thread>();
        var release = new CountDownLatch(1);
        var transportCreated = new java.util.concurrent.atomic.AtomicBoolean();
        Clock blocked = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() {
                entered.complete(Thread.currentThread());
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("state gate timed out");
                    return Instant.parse("2026-10-05T12:00:00Z");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        };
        try (var reporter = new BuildCensusReporter(() -> {
            transportCreated.set(true);
            return ignored -> false;
        }, blocked)) {
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> reporter.submit(host, summary()));
            Thread worker = entered.get(5, TimeUnit.SECONDS);
            assertTrue(worker.isDaemon());
            assertEquals("tpf-build-census", worker.getName());
            Path state = host.configuration().stateDirectory().resolve("state.json");
            assertFalse(Files.exists(state));
            release.countDown();
            for (int retry = 0; retry < 100 && !Files.isRegularFile(state); retry++) Thread.sleep(20);
            assertTrue(Files.isRegularFile(state), "the daemon must persist the observation");
            assertEquals(1, JsonParser.parseString(Files.readString(state)).getAsJsonObject()
                    .getAsJsonObject("pending").size());
            assertFalse(transportCreated.get());
        } finally {
            release.countDown();
        }
    }
    /** Protects the retained state when another writer holds the lock or the destination is a symlink. */
    @Test void lockContentionAndSymlinksDoNotMutateState() throws Exception {
        var host = host(CensusConfiguration.Mode.REPORT); var store = new CensusStateStore(host.configuration().stateDirectory());
        store.observe(host, summary(), clock("2026-10-04"), json -> true);
        Path state = host.configuration().stateDirectory().resolve("state.json"); String before = Files.readString(state);
        try (var channel = java.nio.channels.FileChannel.open(host.configuration().stateDirectory().resolve("state.lock"), StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            assertEquals("state_busy", store.observe(host, summary(), clock("2026-10-05"), json -> { fail("Contended state transmitted"); return false; }).reason());
        }
        assertEquals(before, Files.readString(state));
        Path target = temporary.resolve("protected.txt"); Files.writeString(target, "unchanged");
        Files.delete(state); Files.createSymbolicLink(state, target);
        assertThrows(Exception.class, () -> store.observe(host, summary(), clock("2026-10-05"), json -> true));
        assertEquals("unchanged", Files.readString(target));
    }
    /** Checks compiler error suppression and isolation of exceptions from optional observers. */
    @Test void errorsAndObserverExceptionsCannotTurnIntoReportsOrBuildFailures() {
        var ctx = new PipelineCompilationContext(mock(javax.annotation.processing.ProcessingEnvironment.class), Jsr269SourceInventory.empty(),
                new PipelineCompilerOptions(Map.of()), (severity, message) -> { });
        var called = new java.util.concurrent.atomic.AtomicInteger();
        PipelineCompilationPhase error = new PipelineCompilationPhase() {
            public String name() { return "error"; }
            public void execute(PipelineCompilationContext context) { context.getCompilerDiagnostics().error("invalid"); }
        };
        new PipelineCompiler(List.of(error), ignored -> called.incrementAndGet()).compile(ctx);
        assertEquals(0, called.get());
        var valid = new PipelineCompilationContext(mock(javax.annotation.processing.ProcessingEnvironment.class), Jsr269SourceInventory.empty(),
                new PipelineCompilerOptions(Map.of()), (severity, message) -> { });
        assertDoesNotThrow(() -> new PipelineCompiler(List.of(), ignored -> { throw new IllegalStateException("census unavailable"); }).compile(valid));
    }
    /** Uses two references to the same nested definition to distinguish logical counts from expanded copies. */
    @Test void logicalGraphCountsReusedDefinitionsOnceWithoutModuleModels() throws Exception {
        var ctx = new PipelineCompilationContext(mock(javax.annotation.processing.ProcessingEnvironment.class), Jsr269SourceInventory.empty(),
                new PipelineCompilerOptions(Map.of()), (severity, message) -> { });
        ctx.setOriginalPipelineConfig(Optional.of(temporary.resolve("source.yaml"))); ctx.setOrchestratorGenerated(true);
        var root = new PipelineReference("$root"); var child = new PipelineReference("private-child");
        var type = ClassName.get("private.business", "Customer");
        StepDefinition invoke = StepDefinition.pipeline("private-invoke", type, type, StreamingShape.UNARY_UNARY, List.of(), false, child.logicalId());
        StepDefinition invokeAgain = StepDefinition.pipeline("private-again", type, type, StreamingShape.UNARY_UNARY, List.of(), false, child.logicalId());
        // Mockito constructs a minimal semantic operation without prohibited null constructor arguments.
        StepDefinition operation = mock(StepDefinition.class);
        when(operation.kind()).thenReturn(StepKind.INTERNAL); when(operation.pipelineReference()).thenReturn(Optional.empty());
        when(operation.deferredCompletion()).thenReturn(Optional.empty()); when(operation.streamingShapeHint()).thenReturn(StreamingShape.UNARY_STREAMING);
        ctx.setParsedPipelineDefinitionCatalog(new ParsedPipelineDefinitionCatalog(List.of(invoke, invokeAgain), Map.of(child.logicalId(), List.of(operation))));
        PipelineDefinition childDefinition = new PipelineDefinition(child, "Value", "Value", List.of(PipelineDefinitionStep.direct("x", "Value", "Value", CardinalitySemantics.ONE_TO_MANY)));
        PipelineDefinition rootDefinition = new PipelineDefinition(root, "Value", "Value", List.of(PipelineDefinitionStep.pipeline("a", "Value", "Value", child), PipelineDefinitionStep.pipeline("b", "Value", "Value", child)));
        var linker = new PipelineDefinitionLinker(reference -> Optional.of(childDefinition));
        ctx.setResolvedPipelineDefinitionGraph(linker.link(rootDefinition));
        ctx.setStepModels(List.of()); // module filtering cannot alter census sizes
        var result = new BuildCensusProjector().project(ctx).orElseThrow();
        assertEquals(CountBand.TWO_TO_FIVE, result.sizes().get("pipelines"));
        assertEquals(CountBand.TWO_TO_FIVE, result.sizes().get("steps"));
        String event = new CensusEvent(UUID.randomUUID(), UUID.randomUUID(), LocalDate.of(2026,10,4), "unknown", "unknown", 21, result).json();
        assertFalse(event.contains("private"));
        Files.writeString(Path.of("target/census-client-fixture.json"), event);
        ctx.getCompilerDiagnostics().error("semantic failure"); assertTrue(new BuildCensusProjector().project(ctx).isEmpty());
    }
    /** Measures the compiler-side handoff with the worker blocked on a controlled transport. */
    @Test void synchronousProjectionAndHandoffStayWithinBudgetOnLargeLogicalFixture() throws Exception {
        var ctx = new PipelineCompilationContext(mock(javax.annotation.processing.ProcessingEnvironment.class), Jsr269SourceInventory.empty(),
                new PipelineCompilerOptions(Map.of()), (severity, message) -> { });
        var host = host(CensusConfiguration.Mode.REPORT);
        ctx.setOriginalPipelineConfig(Optional.of(host.originalConfiguration())); ctx.setOrchestratorGenerated(true);
        var root = new PipelineReference("$root"); var child = new PipelineReference("private-child");
        var type = ClassName.get("private.business", "Value");
        List<StepDefinition> authored = new ArrayList<>(); List<PipelineDefinitionStep> linked = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            authored.add(StepDefinition.pipeline("invoke" + i, type, type, StreamingShape.UNARY_UNARY, List.of(), false, child.logicalId()));
            linked.add(PipelineDefinitionStep.pipeline("invoke" + i, "Value", "Value", child));
        }
        var operation = mock(StepDefinition.class);
        when(operation.kind()).thenReturn(StepKind.INTERNAL); when(operation.pipelineReference()).thenReturn(Optional.empty());
        when(operation.deferredCompletion()).thenReturn(Optional.empty());
        ctx.setParsedPipelineDefinitionCatalog(new ParsedPipelineDefinitionCatalog(authored, Map.of(child.logicalId(), List.of(operation))));
        var childDefinition = new PipelineDefinition(child, "Value", "Value", List.of(PipelineDefinitionStep.direct("x", "Value", "Value", CardinalitySemantics.ONE_TO_ONE)));
        var rootDefinition = new PipelineDefinition(root, "Value", "Value", linked);
        ctx.setResolvedPipelineDefinitionGraph(new PipelineDefinitionLinker(reference -> Optional.of(childDefinition)).link(rootDefinition));
        var projector = new BuildCensusProjector(); var blocked = new CountDownLatch(1); var entered = new CountDownLatch(1);
        try (var reporter = new BuildCensusReporter(() -> json -> { entered.countDown(); blocked.await(); return false; }, clock("2026-10-04"))) {
            reporter.submit(host, projector.project(ctx).orElseThrow());
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            for (int i = 0; i < 50; i++) reporter.submit(host, projector.project(ctx).orElseThrow());
            long[] samples = new long[100];
            for (int i = 0; i < samples.length; i++) {
                long start = System.nanoTime(); reporter.submit(host, projector.project(ctx).orElseThrow());
                samples[i] = System.nanoTime() - start;
            }
            Arrays.sort(samples); double p95 = samples[94] / 1_000_000.0;
            System.out.println("Build census projection/handoff p95 (501 logical locations): " + p95 + " ms");
            assertTrue(p95 < 10, "Synchronous census budget exceeded: " + p95 + " ms");
        } finally { blocked.countDown(); }
    }

    /** Races retained-state initialization and checks that only one daily observation escapes. */
    @Test void concurrentFirstUseHasOneRetainedIdentityAndOneDailyAttempt() throws Exception {
        var host = host(CensusConfiguration.Mode.REPORT);
        var sent = new java.util.concurrent.atomic.AtomicInteger();
        try (var builders = Executors.newFixedThreadPool(8)) {
            List<Future<CensusStateStore.Outcome>> results = new ArrayList<>();
            for (int i = 0; i < 32; i++) results.add(builders.submit(() ->
                    new CensusStateStore(host.configuration().stateDirectory()).observe(host, summary(), clock("2026-10-04"),
                            json -> { sent.incrementAndGet(); return true; })));
            for (var result : results) result.get(3, TimeUnit.SECONDS);
        }
        assertEquals(1, sent.get());
        var state = JsonParser.parseString(Files.readString(host.configuration().stateDirectory().resolve("state.json"))).getAsJsonObject();
        assertEquals(1, state.getAsJsonObject("applications").size());
        assertFalse(state.toString().contains(host.originalConfiguration().toString()));
        Path blockedDirectory = temporary.resolve("not-a-directory"); Files.writeString(blockedDirectory, "unchanged");
        assertThrows(java.io.IOException.class, () -> new CensusStateStore(blockedDirectory)
                .observe(host, summary(), clock("2026-10-05"), json -> { fail("Inaccessible state transmitted"); return false; }));
        assertEquals("unchanged", Files.readString(blockedDirectory));
    }

    /** Checks that inspection explains a busy lock without fabricating an event. */
    @Test void previewExplainsLockSuppressionWithoutInventingIdentities() throws Exception {
        var host = host(CensusConfiguration.Mode.PREVIEW);
        new CensusStateStore(host.configuration().stateDirectory()).observe(host, summary(), clock("2026-10-04"), json -> false);
        Path output = host.configuration().previewFile().orElseThrow();
        try (var channel = java.nio.channels.FileChannel.open(host.configuration().stateDirectory().resolve("state.lock"), StandardOpenOption.WRITE);
             var lock = channel.lock();
             var reporter = new BuildCensusReporter(() -> { fail("Preview initialized network"); return json -> false; }, clock("2026-10-04"))) {
            reporter.submit(host, summary());
            for (int i = 0; i < 100 && !Files.exists(output); i++) Thread.sleep(10);
            var preview = JsonParser.parseString(Files.readString(output)).getAsJsonObject();
            assertEquals("state_busy", preview.get("reason").getAsString());
            assertFalse(preview.get("event_available").getAsBoolean()); assertFalse(preview.has("event"));
        }
    }

    /** Checks renewal across a year boundary in a host time zone different from UTC. */
    @Test void weeklyRenewalUsesUtcIsoWeekAcrossYearBoundary() throws Exception {
        var host = host(CensusConfiguration.Mode.REPORT); var store = new CensusStateStore(host.configuration().stateDirectory());
        var sent = new java.util.concurrent.atomic.AtomicInteger(); CensusTransport transport = json -> { sent.incrementAndGet(); return true; };
        store.observe(host, summary(), clock("2026-12-31"), transport);
        store.observe(host, summary(), clock("2027-01-01"), transport);
        assertEquals(1, sent.get(), "January 1 belongs to the same ISO week as December 31");
        store.observe(host, summary(), Clock.fixed(Instant.parse("2027-01-04T00:01:00Z"), ZoneId.of("Pacific/Honolulu")), transport);
        assertEquals(2, sent.get(), "Renewal uses UTC Monday, regardless of the host clock zone");
    }
    /** Holds the first delivery open and uses a FIFO sentinel to count all accepted pending work. */
    @Test void saturatedQueueDropsExcessAndCoalescesTheLatestPendingApplication() throws Exception {
        var first = host(CensusConfiguration.Mode.REPORT); var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1); var delivered = new CountDownLatch(9);
        var sentinelDelivered = new CountDownLatch(1);
        List<String> events = new CopyOnWriteArrayList<>();
        try (var reporter = new BuildCensusReporter(() -> json -> {
            entered.countDown(); release.await(); events.add(json); delivered.countDown();
            if (JsonParser.parseString(json).getAsJsonObject().get("transport").getAsString().equals("GRPC")) sentinelDelivered.countDown();
            // Queue behavior is independent of acknowledgement; avoid a final asynchronous state write after test teardown.
            return false;
        }, clock("2026-10-04"))) {
            reporter.submit(first, summary()); assertTrue(entered.await(2, TimeUnit.SECONDS));
            for (int i = 0; i < 9; i++) {
                Path source = Files.writeString(temporary.resolve("pending" + i + ".yaml"), "private");
                var pending = new BuildCensusHostContext(source, first.configuration()); reporter.submit(pending, summary());
                if (i == 0) reporter.submit(pending, new BuildCensusSummary(summary().sizes(), summary().featureCounts(),
                        summary().transport(), BuildCensusSummary.Platform.FUNCTION, summary().runtimeLayout()));
            }
            release.countDown(); assertTrue(delivered.await(4, TimeUnit.SECONDS));
            // A FIFO sentinel observes all earlier accepted work before the final count.
            var sentinel = new BuildCensusHostContext(Files.writeString(temporary.resolve("sentinel.yaml"), "private"), first.configuration());
            reporter.submit(sentinel, new BuildCensusSummary(summary().sizes(), summary().featureCounts(),
                    BuildCensusSummary.Transport.GRPC, summary().platform(), summary().runtimeLayout()));
            assertTrue(sentinelDelivered.await(2, TimeUnit.SECONDS));
            assertEquals(10, events.size());
            assertEquals(1, events.stream().map(json -> JsonParser.parseString(json).getAsJsonObject())
                    .filter(event -> event.get("platform").getAsString().equals("FUNCTION")).count());
        } finally { release.countDown(); }
    }

    /** Injects invalid identifiers and checks that preview rejects them without rewriting the state. */
    @Test void nonrandomPersistedIdentityCannotAppearInPreviewOrBeResetSilently() throws Exception {
        var host = host(CensusConfiguration.Mode.PREVIEW); var store = new CensusStateStore(host.configuration().stateDirectory());
        store.observe(host, summary(), clock("2026-10-04"), json -> { fail("Preview transmitted"); return false; });
        Path state = host.configuration().stateDirectory().resolve("state.json");
        var original = JsonParser.parseString(Files.readString(state)).getAsJsonObject();
        String v1 = "2d1833c0-1dd2-11b2-8234-123456789abc";
        for (boolean installation : new boolean[] {true, false}) {
            var damaged = original.deepCopy();
            if (installation) damaged.addProperty("installation", v1);
            else damaged.getAsJsonObject("applications").entrySet().iterator().next().getValue().getAsJsonObject().addProperty("identity", v1);
            String corrupt = damaged.toString(); Files.writeString(state, corrupt);
            assertThrows(java.io.IOException.class, () -> store.observe(host, summary(), clock("2026-10-05"), json -> {
                fail("Invalid retained identity transmitted"); return false;
            }));
            assertEquals(corrupt, Files.readString(state));
        }
    }

    /** Approved releases default to report without a Maven extension while preserving all opt-out and CI gates. */
    @Test void approvedReleaseDefaultsToReportWhileHonouringOptOutAndCi() {
        var properties = new Properties();
        properties.setProperty("user.home", temporary.toString());
        properties.setProperty("os.name", "Linux");
        String stateDir = temporary.resolve("state").toString();
        var persistentEnv = Map.of("TPF_CENSUS_STATE_DIR", stateDir, "TPF_CENSUS_STATE_PERSISTENT", "true");
        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.resolve(Map.of(), persistentEnv, properties, false, false).mode());
        assertEquals(CensusConfiguration.Mode.REPORT, CensusConfiguration.resolve(Map.of(), persistentEnv, properties, false, true).mode());
        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.resolve(Map.of("tpf.census.enabled", "false"), persistentEnv, properties, false, true).mode());
        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.resolve(Map.of(),
                Map.of("TPF_CENSUS_STATE_DIR", stateDir, "TPF_CENSUS_STATE_PERSISTENT", "true", "TPF_CENSUS_ENABLED", "false"),
                properties, false, true).mode());
        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.resolve(Map.of(),
                Map.of("TPF_CENSUS_STATE_DIR", stateDir, "TPF_CENSUS_STATE_PERSISTENT", "true", "TPF_CENSUS_MODE", "off"),
                properties, false, true).mode());
        assertEquals(CensusConfiguration.Mode.OFF, CensusConfiguration.resolve(Map.of(),
                Map.of("TPF_CENSUS_STATE_DIR", stateDir, "CI", "true"), properties, false, true).mode());
        assertEquals(CensusConfiguration.Mode.REPORT, CensusConfiguration.resolve(Map.of(),
                Map.of("TPF_CENSUS_STATE_DIR", stateDir, "CI", "true", "TPF_CENSUS_STATE_PERSISTENT", "true"),
                properties, false, true).mode());
        var previewOptions = Map.of("tpf.census.mode", "preview", "tpf.census.preview", temporary.resolve("preview.json").toString());
        assertEquals(CensusConfiguration.Mode.PREVIEW, CensusConfiguration.resolve(previewOptions, persistentEnv, properties, false, true).mode());
    }

    /** Fallback drain skips immediately without sending when sender.lock is already held. */
    @Test void exclusiveDrainSkipsWhenSenderLockIsHeld() throws Exception {
        var host = host(CensusConfiguration.Mode.OUTBOX);
        var state = host.configuration().stateDirectory();
        var store = new CensusStateStore(state);
        assertEquals("queued", store.observe(host, summary(), Clock.systemUTC(), ignored -> fail("Staging sent a request")).reason());
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/observations", exchange -> {
            requests.incrementAndGet();
            try (exchange) { exchange.sendResponseHeaders(204, -1); }
        });
        server.start();
        try (var channel = java.nio.channels.FileChannel.open(state.resolve("sender.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                var held = channel.tryLock()) {
            assertNotNull(held);
            LocalCensusSender.drainExclusive(state,
                    java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/observations"));
            assertEquals(0, requests.get(), "busy sender lock must prevent duplicate drain");
        } finally {
            server.stop(0);
        }
    }

    /** Default report mode without a host socket stages to the outbox, launches the detached sender, and deduplicates rebuilds. */
    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs({org.junit.jupiter.api.condition.OS.LINUX, org.junit.jupiter.api.condition.OS.MAC})
    void defaultReporterStagesOutboxAndLaunchesDetachedSenderWithoutExtension() throws Exception {
        var host = host(CensusConfiguration.Mode.REPORT);
        var state = host.configuration().stateDirectory();
        var received = new CountDownLatch(1);
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/observations", exchange -> {
            requests.incrementAndGet();
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(204, -1);
                received.countDown();
            }
        });
        server.start();
        try (var reporter = new BuildCensusReporter(Clock.systemUTC(),
                () -> Optional.of(java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/observations")))) {
            reporter.submit(host, summary());
            assertTrue(received.await(5, TimeUnit.SECONDS), "detached sender must deliver without Maven extension");
            Path stateFile = state.resolve("state.json");
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < deadline && !JsonParser.parseString(Files.readString(stateFile))
                    .getAsJsonObject().getAsJsonObject("pending").isEmpty()) Thread.sleep(20);
            assertTrue(JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject().getAsJsonObject("pending").isEmpty());
            reporter.submit(host, summary());
            Thread.sleep(300);
            assertEquals(1, requests.get(), "unchanged rebuild in same week must not resend");
        } finally {
            server.stop(0);
        }
    }

}
