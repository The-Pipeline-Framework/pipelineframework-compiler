package org.pipelineframework.processor.census;

import java.net.URI;
import java.nio.file.*;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Bounded, daemon-only build shell. Stages locally and delegates delivery without blocking on networking. */
public final class BuildCensusReporter implements AutoCloseable {
    private static final Duration LOCAL_FLUSH_LIMIT = Duration.ofMillis(125);
    private record Candidate(BuildCensusHostContext host, BuildCensusSummary summary) { }
    // Different preview destinations must not replace each other in a shared build host.
    private record Key(Path anchor, CensusConfiguration configuration) { }
    private final ConcurrentMap<Key, Candidate> pending = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor worker;
    private final Supplier<CensusTransport> transport;
    private final Clock clock;
    private final boolean detachedOutboxDelivery;
    private final Supplier<Optional<URI>> endpointSupplier;
    private final Object localStageMonitor = new Object();
    private int localStageInFlight;
    /** Creates the shared daemon with the standard clock and outbox-backed detached delivery. */
    public BuildCensusReporter() {
        this(HttpsCensusTransport::new, Clock.systemUTC(), true,
                () -> CensusConfiguration.resolvedEndpoint(System.getenv(), System.getProperties()));
    }
    /** Creates a worker that starts only on submission and expires when idle. */
    public BuildCensusReporter(Supplier<CensusTransport> transport, Clock clock) {
        this(transport, clock, false, Optional::empty);
    }
    /** Package-private constructor for testing detached outbox delivery against a loopback endpoint. */
    BuildCensusReporter(Clock clock, Supplier<Optional<URI>> endpointSupplier) {
        this(HttpsCensusTransport::new, clock, true, endpointSupplier);
    }
    private BuildCensusReporter(Supplier<CensusTransport> transport, Clock clock, boolean detachedOutboxDelivery,
            Supplier<Optional<URI>> endpointSupplier) {
        this.transport = transport; this.clock = clock;
        this.detachedOutboxDelivery = detachedOutboxDelivery; this.endpointSupplier = endpointSupplier;
        worker = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8), runnable -> {
            Thread thread = new Thread(runnable, "tpf-build-census"); thread.setDaemon(true); return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        worker.allowCoreThreadTimeOut(true);
    }
    /** Offers hosted outbox work over local IPC and hands all retained-state work to the daemon. */
    public void submit(BuildCensusHostContext host, BuildCensusSummary summary) {
        if (host.configuration().mode() == CensusConfiguration.Mode.OFF) return;
        if (host.configuration().mode() == CensusConfiguration.Mode.OUTBOX && host.configuration().hostSocket().isPresent()) {
            BuildCensusOutbox.stage(new BuildCensusObservation(host, summary));
            return;
        }
        var key = new Key(host.originalConfiguration().toAbsolutePath().normalize(), host.configuration());
        if (pending.put(key, new Candidate(host, summary)) != null) return;
        boolean trackedLocalStage = detachedOutboxDelivery && host.configuration().mode() == CensusConfiguration.Mode.REPORT;
        if (trackedLocalStage) beginLocalStage();
        try {
            worker.execute(() -> consume(key, trackedLocalStage));
            if (trackedLocalStage) awaitLocalStage(LOCAL_FLUSH_LIMIT);
        } catch (RejectedExecutionException full) {
            pending.remove(key);
            if (trackedLocalStage) endLocalStage();
        }
    }
    /** Checks preview paths and handles state or transport failures off the compiler thread. */
    private void consume(Key key, boolean trackedLocalStage) {
        boolean releasePending = trackedLocalStage;
        try {
            Candidate candidate = pending.remove(key);
            if (candidate == null) return;
            var state = new CensusStateStore(candidate.host.configuration().stateDirectory());
            if (candidate.host.configuration().mode() == CensusConfiguration.Mode.PREVIEW) {
                var destination = candidate.host.previewDestination();
                if (destination.isEmpty()) {
                    System.err.println("TPF build census: preview skipped because the destination is not permitted.");
                    return;
                }
                String contents;
                try {
                    var outcome = state.observe(candidate.host, candidate.summary, clock, json -> false);
                    contents = outcome.preview().orElseGet(() -> unavailablePreview(outcome.reason()));
                } catch (Exception unavailable) {
                    contents = unavailablePreview("state_or_preview_unavailable");
                }
                // Recheck the boundary, then publish through the validated canonical path,
                // never through the caller's potentially retargeted directory alias.
                if (destination.equals(candidate.host.previewDestination())) {
                    state.writePreview(destination.orElseThrow(), contents);
                }
            } else if (candidate.host.configuration().mode() == CensusConfiguration.Mode.OUTBOX) {
                var directory = candidate.host.outboxDirectory();
                if (directory.isPresent()) {
                    new CensusStateStore(directory.orElseThrow()).observe(candidate.host, candidate.summary, clock, ignored -> false);
                }
            } else if (detachedOutboxDelivery) {
                releasePending = reportThroughOutbox(candidate.host, candidate.summary, releasePending);
            } else {
                state.observe(candidate.host, candidate.summary, clock, json -> transport.get().send(json));
            }
        } catch (Exception unavailable) { /* Optional census cannot alter build results. */ }
        finally {
            if (releasePending) endLocalStage();
        }
    }
    /** Stages an eligible observation into retained state and hands delivery to a detached sender when available. */
    private boolean reportThroughOutbox(BuildCensusHostContext host, BuildCensusSummary summary, boolean releasePending) throws Exception {
        var directory = host.outboxDirectory();
        if (directory.isEmpty()) return releasePending;
        var endpoint = endpointSupplier.get();
        if (endpoint.isEmpty()) return releasePending;
        Path stateDirectory = directory.orElseThrow();
        var store = new CensusStateStore(stateDirectory);
        var outboxHost = new BuildCensusHostContext(host.originalConfiguration(),
                new CensusConfiguration(CensusConfiguration.Mode.OUTBOX, stateDirectory, Optional.empty()),
                host.packagedRoots());
        var outcome = store.observe(outboxHost, summary, clock, ignored -> false);
        if (!outcome.reason().equals("queued") && !store.hasPending(clock)) return releasePending;
        String os = System.getProperty("os.name", "");
        var classpath = (os.startsWith("Linux") || os.startsWith("Mac"))
                ? LocalCensusSender.defaultClasspath() : Optional.<String>empty();
        if (classpath.isPresent()) {
            LocalCensusSender.launchForMaven(stateDirectory, classpath.orElseThrow(), endpoint.orElseThrow());
            return releasePending;
        }
        // Never hold JVM shutdown open for network delivery on platforms without detached process launch.
        if (releasePending) {
            endLocalStage();
            releasePending = false;
        }
        BuildCensusOutbox.drain(new CensusConfiguration(CensusConfiguration.Mode.OUTBOX, stateDirectory, Optional.empty()),
                new HttpsCensusTransport(endpoint.orElseThrow()));
        return releasePending;
    }
    private void beginLocalStage() {
        synchronized (localStageMonitor) {
            localStageInFlight++;
        }
    }
    private void endLocalStage() {
        synchronized (localStageMonitor) {
            if (localStageInFlight > 0 && --localStageInFlight == 0) {
                localStageMonitor.notifyAll();
            }
        }
    }
    private void awaitLocalStage(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (localStageMonitor) {
            while (localStageInFlight > 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                try {
                    localStageMonitor.wait(remaining / 1_000_000L, (int) (remaining % 1_000_000L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }
    /** Describes a suppressed preview without exposing private context. */
    private String unavailablePreview(String reason) {
        return new com.google.gson.Gson().toJson(java.util.Map.of("event_available", false, "reason", reason));
    }
    /** Discards remaining work without waiting for network delivery. */
    @Override public void close() {
        worker.shutdownNow();
        pending.clear();
        synchronized (localStageMonitor) {
            localStageInFlight = 0;
            localStageMonitor.notifyAll();
        }
    }
}
