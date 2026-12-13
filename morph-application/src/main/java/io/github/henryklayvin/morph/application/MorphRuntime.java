package io.github.henryklayvin.morph.application;

import io.github.henryklayvin.morph.contracts.ConversionProvider;
import io.github.henryklayvin.morph.engine.EngineConfig;
import io.github.henryklayvin.morph.engine.Isolation;
import io.github.henryklayvin.morph.engine.MorphEngine;
import io.github.henryklayvin.morph.engine.NetworkSandbox;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Properties;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

/**
 * Composition root shared by the CLI and Morph Local: both get the same engine with the same providers.
 *
 * <p>Providers come only from the application's own class path. There is no plug-in directory: loading third-party
 * code is out of scope until it can be isolated.
 */
public final class MorphRuntime implements AutoCloseable {

    /** Extra options for the JVMs that run conversions, one per line. */
    public static final String WORKER_OPTIONS_PROPERTY = "morph.worker.jvmOptions";

    private final MorphEngine engine;
    private final List<String> providerFailures;

    private MorphRuntime(MorphEngine engine, List<String> providerFailures) {
        this.engine = engine;
        this.providerFailures = List.copyOf(providerFailures);
    }

    public static MorphRuntime start(EngineConfig config) throws IOException {
        List<String> failures = new ArrayList<>();
        return new MorphRuntime(new MorphEngine(config, loadProviders(failures)), failures);
    }

    /**
     * Conversions in child processes, each started from this same installation with the same providers
     * (docs/adr/0015).
     */
    public static Isolation childProcesses() {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        List<String> options = new ArrayList<>(List.of("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true",
                        // Running out of memory ends the child at once, and the engine reports it.
                        "-XX:+ExitOnOutOfMemoryError",
                        // One conversion, one thread of work: the simplest collector starts fastest and uses least.
                        "-XX:+UseSerialGC"));
        // Diagnostics, and the tests that watch what the children do: further options, one per line.
        String extra = System.getProperty(WORKER_OPTIONS_PROPERTY);
        if (extra != null) {
            extra.lines().filter(line -> !line.isBlank()).forEach(options::add);
        }
        return Isolation.childProcess(java, System.getProperty("java.class.path"), WorkerMain.class.getName(),
                options).withSandbox(NetworkSandbox.detect());
    }

    /** @param failures receives the reason of every provider that could not be loaded */
    static List<ConversionProvider> loadProviders(List<String> failures) {
        // Conversions never need a display, and AWT must not try to open one on servers or over SSH.
        System.setProperty("java.awt.headless", "true");
        List<ConversionProvider> providers = new ArrayList<>();
        Iterator<ConversionProvider> iterator = ServiceLoader
                .load(ConversionProvider.class, MorphRuntime.class.getClassLoader()).iterator();
        while (true) {
            try {
                if (!iterator.hasNext()) {
                    break;
                }
                providers.add(iterator.next());
            } catch (ServiceConfigurationError | LinkageError e) {
                // One broken provider must not disable the others; `morph doctor` reports it.
                failures.add(e.getMessage());
            }
        }
        return providers;
    }

    public MorphEngine engine() {
        return engine;
    }

    public List<String> providerFailures() {
        return providerFailures;
    }

    public static String version() {
        Properties properties = new Properties();
        try (InputStream in = MorphRuntime.class.getResourceAsStream("build.properties")) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException e) {
            // Falls through to the default.
        }
        return properties.getProperty("version", "dev");
    }

    @Override
    public void close() {
        engine.close();
    }
}
