package io.github.henryklayvin.morph.engine;

import io.github.henryklayvin.morph.contracts.ResourceLimits;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * @param workers         simultaneous conversions; work is CPU-bound, hence platform threads and a small number
 * @param cancelGrace     how long a job may ignore a cancellation before being reported as finished anyway
 * @param isolation       whether providers run in this process or in child processes
 */
public record EngineConfig(Path temporaryRoot, int workers, Duration cancelGrace, ResourceLimits limits,
        Isolation isolation) {

    public EngineConfig {
        Objects.requireNonNull(temporaryRoot, "temporaryRoot");
        Objects.requireNonNull(cancelGrace, "cancelGrace");
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(isolation, "isolation");
        if (workers < 1) {
            throw new IllegalArgumentException("At least one worker is required");
        }
    }

    /** Providers in this process. */
    public EngineConfig(Path temporaryRoot, int workers, Duration cancelGrace, ResourceLimits limits) {
        this(temporaryRoot, workers, cancelGrace, limits, Isolation.none());
    }

    public static EngineConfig withWorkers(int workers) {
        ResourceLimits base = ResourceLimits.defaults();
        // All workers together may use 60% of the heap; the rest is headroom for the JVM and the front end. With
        // child processes the same figure sizes each child, which keeps their sum in proportion to the machine.
        long perJob = Math.max(64L << 20, Runtime.getRuntime().maxMemory() * 6 / 10 / workers);
        ResourceLimits limits = new ResourceLimits(base.maxInputBytes(), base.maxOutputBytes(), base.maxPixels(),
                perJob, base.maxPages(), base.timeout());
        return new EngineConfig(Path.of(System.getProperty("java.io.tmpdir")), workers, Duration.ofSeconds(5),
                limits);
    }

    public EngineConfig withIsolation(Isolation newIsolation) {
        return new EngineConfig(temporaryRoot, workers, cancelGrace, limits, newIsolation);
    }

    public static int defaultWorkers() {
        return Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 4);
    }
}
