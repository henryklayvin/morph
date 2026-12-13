package io.github.henryklayvin.morph.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.henryklayvin.morph.contracts.ConversionOptions;
import io.github.henryklayvin.morph.contracts.ConversionRequest;
import io.github.henryklayvin.morph.contracts.ConversionRequest.ConflictPolicy;
import io.github.henryklayvin.morph.contracts.ConversionRequest.InputFile;
import io.github.henryklayvin.morph.contracts.ConversionRequest.OutputSpec;
import io.github.henryklayvin.morph.contracts.ErrorCode;
import io.github.henryklayvin.morph.contracts.FormatId;
import io.github.henryklayvin.morph.contracts.MorphException;
import io.github.henryklayvin.morph.contracts.ResourceLimits;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A conversion process that tries to reach the network, here a listener on this machine's loopback. Without the
 * sandbox it gets through, which proves the attempt is real; with it, nothing arrives.
 */
@Timeout(60)
class NetworkSandboxTest {

    @TempDir
    Path temp;

    @Test
    void withoutTheSandboxAConverterCanReachOut() throws Exception {
        Attempt attempt = attempt(NetworkSandbox.none("control"));
        assertEquals(List.of("connected"), attempt.warnings());
        assertTrue(attempt.arrived(), "the listener must have seen the connection");
    }

    /** Skipped only where the system offers no sandbox (Windows); scripts/test-report.mjs keeps it that way. */
    @Test
    void inTheSandboxNothingGetsOut() throws Exception {
        NetworkSandbox sandbox = NetworkSandbox.detect();
        Assumptions.assumeTrue(sandbox.blocks(), sandbox.description());
        Attempt attempt = attempt(sandbox);
        assertEquals(List.of("blocked"), attempt.warnings());
        assertFalse(attempt.arrived());
    }

    /** The sandbox command replaces itself with the child: what the engine kills is the converter itself. */
    @Test
    void aSandboxedConverterIsStillKilledAtTheTimeout() throws Exception {
        NetworkSandbox sandbox = NetworkSandbox.detect();
        Assumptions.assumeTrue(sandbox.blocks(), sandbox.description());
        Path input = Files.write(temp.resolve("photo.png"), FakeProvider.PNG_BYTES);
        Isolation isolation = Isolation.childProcess(java(), System.getProperty("java.class.path"),
                FakeWorkerMain.class.getName(), List.of("-Dmorph.fake=hang")).withSandbox(sandbox);
        ResourceLimits base = ResourceLimits.defaults();
        ResourceLimits quick = new ResourceLimits(base.maxInputBytes(), base.maxOutputBytes(), base.maxPixels(),
                base.maxWorkingMemoryBytes(), base.maxPages(), Duration.ofSeconds(2));
        try (MorphEngine engine = new MorphEngine(new EngineConfig(temp.resolve("work"), 1, Duration.ofSeconds(1),
                quick, isolation), List.of(FakeProvider.pngToJpeg(FakeProvider::writeJpeg)))) {
            MorphException e = assertThrows(MorphException.class, () -> engine.convert(new ConversionRequest(
                    List.of(InputFile.of(input)), FormatId.of("jpeg"), ConversionOptions.NONE,
                    new OutputSpec(temp.resolve("out"), "photo", null, ConflictPolicy.FAIL), quick)));
            assertEquals(ErrorCode.TIMED_OUT, e.code());
        }
        assertEquals(List.of(), ProcessHandle.current().children().filter(ProcessHandle::isAlive).toList());
    }

    @Test
    void theSandboxIsDescribedEitherWay() {
        NetworkSandbox sandbox = NetworkSandbox.detect();
        assertFalse(sandbox.description().isBlank());
        assertEquals(sandbox.blocks(), !sandbox.prefix().isEmpty());
        if (System.getProperty("os.name").startsWith("Windows")) {
            assertFalse(sandbox.blocks(), "no sandbox is claimed where there is none");
        }
    }

    private record Attempt(List<String> warnings, boolean arrived) {
    }

    private Attempt attempt(NetworkSandbox sandbox) throws Exception {
        Path input = Files.write(temp.resolve("photo.png"), FakeProvider.PNG_BYTES);
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Boolean> arrived = CompletableFuture.supplyAsync(() -> accept(listener));
            Isolation isolation = Isolation.childProcess(java(), System.getProperty("java.class.path"),
                    FakeWorkerMain.class.getName(), List.of("-Dmorph.fake=network",
                            "-Dmorph.fake.port=" + listener.getLocalPort())).withSandbox(sandbox);
            ResourceLimits limits = ResourceLimits.defaults();
            List<String> warnings;
            try (MorphEngine engine = new MorphEngine(new EngineConfig(temp.resolve("work"), 1, Duration.ofSeconds(1),
                    limits, isolation), List.of(FakeProvider.pngToJpeg(FakeProvider::writeJpeg)))) {
                warnings = engine.convert(new ConversionRequest(List.of(InputFile.of(input)), FormatId.of("jpeg"),
                        ConversionOptions.NONE, new OutputSpec(temp.resolve("out"), "photo", null,
                                ConflictPolicy.RENAME), limits)).warnings();
            }
            listener.close(); // ends the wait if nothing came
            return new Attempt(warnings, arrived.get(10, TimeUnit.SECONDS));
        }
    }

    private static boolean accept(ServerSocket listener) {
        try {
            listener.setSoTimeout(30_000);
            try (Socket socket = listener.accept()) {
                return socket.getInputStream().read() == 1;
            }
        } catch (SocketTimeoutException e) {
            return false;
        } catch (IOException e) {
            return false; // closed by the test: nothing arrived
        }
    }

    private static Path java() {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        return Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
    }
}
