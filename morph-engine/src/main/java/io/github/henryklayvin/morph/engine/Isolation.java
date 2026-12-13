package io.github.henryklayvin.morph.engine;

import io.github.henryklayvin.morph.contracts.ResourceLimits;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Where providers run. In a child process a file that hangs a decoder, exhausts memory or crashes native code takes
 * down only that process, which can be killed; in this one it takes down Morph (docs/adr/0015).
 *
 * @param java       the {@code java} executable for the child
 * @param classPath  class path of the child; it must contain the providers and {@code mainClass}
 * @param mainClass  class whose {@code main} serves one conversion through {@link IsolatedWorker}
 * @param jvmOptions further options for the child JVM
 * @param sandbox    how the child is kept off the network, if the system allows it (docs/adr/0016)
 */
public record Isolation(boolean enabled, Path java, String classPath, String mainClass, List<String> jvmOptions,
        NetworkSandbox sandbox) {

    /** Heap of a child beyond what the conversion may use: class metadata, buffers of the decoders, the JVM. */
    static final long HEAP_HEADROOM = 256L << 20;

    public Isolation {
        jvmOptions = List.copyOf(jvmOptions);
        Objects.requireNonNull(sandbox, "sandbox");
        if (enabled) {
            Objects.requireNonNull(java, "java");
            Objects.requireNonNull(classPath, "classPath");
            Objects.requireNonNull(mainClass, "mainClass");
        }
    }

    /** Providers run in the Morph process itself. */
    public static Isolation none() {
        return new Isolation(false, null, null, null, List.of(),
                NetworkSandbox.none("conversões no próprio processo"));
    }

    /** Each conversion runs in a new child JVM, with the network the system gives it. */
    public static Isolation childProcess(Path java, String classPath, String mainClass, List<String> jvmOptions) {
        return new Isolation(true, java, classPath, mainClass, jvmOptions, NetworkSandbox.none("não solicitado"));
    }

    public Isolation withSandbox(NetworkSandbox newSandbox) {
        return new Isolation(enabled, java, classPath, mainClass, jvmOptions, newSandbox);
    }

    /** The operating system enforces this ceiling, unlike the estimates checked by the providers. */
    static long heapFor(ResourceLimits limits) {
        return limits.maxWorkingMemoryBytes() + HEAP_HEADROOM;
    }
}
