package org.pipelineframework.processor.census;

import com.google.gson.Gson;
import org.pipelineframework.annotation.PipelineStep;
import java.io.File;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** One-shot build-time sender for the approved fixed endpoint or a literal loopback test. */
public final class LocalCensusSender {
    private LocalCensusSender() { }

    /** Resolves the minimal classpath required to launch the detached sender from the current artifact. */
    static Optional<String> defaultClasspath() {
        try {
            return Optional.of(String.join(File.pathSeparator,
                    List.of(location(LocalCensusSender.class), location(Gson.class), location(PipelineStep.class))));
        } catch (Exception unavailable) {
            return Optional.empty();
        }
    }

    private static String location(Class<?> owner) throws Exception {
        return Path.of(owner.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    /** Starts from Maven's session-end callback, independently of the lifetime of its JVM. */
    static void launchForMaven(Path state, String classpath, URI endpoint) throws Exception {
        if (!allowed(endpoint) || !state.isAbsolute()) return;
        // Reap the small launcher independently. The sender is not a child Maven must retain.
        // Pass every argument positionally, without interpolating paths into shell code.
        new ProcessBuilder("/bin/sh", "-c", "\"$@\" &", "tpf-census-launch",
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, LocalCensusSender.class.getName(), state.toString(), endpoint.toString())
                .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
    }

    /** Drains a single bounded batch. Concurrent helper processes never send from the same installation. */
    public static void main(String[] args) {
        if (args.length != 2) return;
        try {
            drainExclusive(Path.of(args[0]), URI.create(args[1]));
        } catch (Exception unavailable) {
            // The retained outbox is available to a later sender.
        }
    }

    /** Drains one bounded batch under a non-blocking cross-process lock; skips immediately if busy. */
    static void drainExclusive(Path state, URI endpoint) throws Exception {
        if (!allowed(endpoint) || !state.isAbsolute() || Files.isSymbolicLink(state)
                || !Files.isRegularFile(state.resolve("state.json"), LinkOption.NOFOLLOW_LINKS)) return;
        Path lockPath = state.resolve("sender.lock");
        if (Files.isSymbolicLink(lockPath)) return;
        Set<java.nio.file.OpenOption> openOptions = Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try (var channel = openSenderLock(lockPath, openOptions)) {
            var lock = tryLockNonBlocking(channel);
            if (lock.isEmpty()) return;
            try (var ignored = lock.orElseThrow()) {
                var configuration = new CensusConfiguration(CensusConfiguration.Mode.OUTBOX, state, Optional.empty());
                BuildCensusOutbox.drain(configuration, new HttpsCensusTransport(endpoint));
            }
        }
    }

    private static FileChannel openSenderLock(Path lockPath, Set<java.nio.file.OpenOption> openOptions) throws Exception {
        if (lockPath.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return FileChannel.open(lockPath, openOptions,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        }
        return FileChannel.open(lockPath, openOptions);
    }

    private static Optional<java.nio.channels.FileLock> tryLockNonBlocking(FileChannel channel) throws Exception {
        try {
            return Optional.ofNullable(channel.tryLock());
        } catch (OverlappingFileLockException busy) {
            return Optional.empty();
        }
    }

    /** Limits delivery to the approved endpoint and controlled loopback probes. */
    private static boolean allowed(URI endpoint) {
        return CensusRelease.endpoint(endpoint.toString()).isPresent()
                || CensusRelease.ENABLED && CensusRelease.ENDPOINT.equals(endpoint);
    }
}
