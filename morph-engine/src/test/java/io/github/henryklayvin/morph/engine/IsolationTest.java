package io.github.henryklayvin.morph.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.henryklayvin.morph.contracts.ConversionOptions;
import io.github.henryklayvin.morph.contracts.ConversionRequest;
import io.github.henryklayvin.morph.contracts.ConversionRequest.ConflictPolicy;
import io.github.henryklayvin.morph.contracts.ConversionRequest.InputFile;
import io.github.henryklayvin.morph.contracts.ConversionRequest.OutputSpec;
import io.github.henryklayvin.morph.contracts.ConversionResult;
import io.github.henryklayvin.morph.contracts.ErrorCode;
import io.github.henryklayvin.morph.contracts.FormatId;
import io.github.henryklayvin.morph.contracts.MorphException;
import io.github.henryklayvin.morph.contracts.ResourceLimits;
import io.github.henryklayvin.morph.contracts.StandardFormats;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The engine against child processes that misbehave the way a hostile file can make a converter misbehave: hang,
 * exhaust memory, crash, corrupt the protocol, or point outside the work directory.
 */
@Timeout(60)
class IsolationTest {

    /** Small enough for memory exhaustion to be quick: the child gets this plus the headroom. */
    private static final ResourceLimits LIMITS = new ResourceLimits(512L << 20, 1L << 30, 100_000_000L, 16L << 20,
            100, Duration.ofSeconds(30));

    @TempDir
    Path temp;

    private Path input;
    private Path out;
    private Path work;

    @BeforeEach
    void setUp() throws IOException {
        input = Files.write(temp.resolve("photo.png"), FakeProvider.PNG_BYTES);
        out = temp.resolve("out");
        work = temp.resolve("work");
    }

    @AfterEach
    void noChildSurvives() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (children().findAny().isPresent() && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }
        assertEquals(List.of(), children().map(p -> p.info().command().orElse("?")).toList());
    }

    @Test
    void aConversionInAChildIsDeliveredLikeAnyOther() throws Exception {
        ConversionResult result;
        try (MorphEngine engine = engine("ok")) {
            result = engine.convert(request(LIMITS));
        }
        assertArrayEquals(FakeProvider.JPEG_BYTES, Files.readAllBytes(out.resolve("photo.jpg")));
        assertEquals(List.of("aviso  com controle"), result.warnings(), "control characters never reach the user");
        String childTemp = result.outputs().getFirst().properties().get("tmpdir");
        assertTrue(Path.of(childTemp).startsWith(work.toRealPath()), "temporary files of the child: " + childTemp);
        assertEquals(List.of(), filesUnder(work));
    }

    @Test
    void aConverterThatNeverEndsIsKilledAtTheTimeout() throws Exception {
        ResourceLimits quick = new ResourceLimits(LIMITS.maxInputBytes(), LIMITS.maxOutputBytes(),
                LIMITS.maxPixels(), LIMITS.maxWorkingMemoryBytes(), LIMITS.maxPages(), Duration.ofSeconds(2));
        try (MorphEngine engine = engine("hang")) {
            long start = System.nanoTime();
            assertEquals(ErrorCode.TIMED_OUT, failure(engine, request(quick)).code());
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(15));
            assertEquals(List.of(), children().toList(), "the child is gone as soon as the job ends");
        }
        assertFalse(Files.exists(out));
    }

    @Test
    void cancellingKillsTheChild() throws Exception {
        try (MorphEngine engine = engine("hang")) {
            ConversionJob job = engine.submit(request(LIMITS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (children().findAny().isEmpty()) {
                assertTrue(System.nanoTime() < deadline, "the child never started");
                TimeUnit.MILLISECONDS.sleep(20);
            }
            job.cancel();
            assertEquals(ErrorCode.CANCELLED, assertThrows(MorphException.class, job::await).code());
        }
        assertEquals(List.of(), filesUnder(work));
    }

    @Test
    void runningOutOfMemoryIsReportedAndContained() throws Exception {
        try (MorphEngine engine = engine("oom")) {
            assertEquals(ErrorCode.RESOURCE_LIMIT_EXCEEDED, failure(engine, request(LIMITS)).code());
            assertEquals(ErrorCode.RESOURCE_LIMIT_EXCEEDED, failure(engine, request(LIMITS)).code(),
                    "the engine itself is untouched and keeps working");
        }
    }

    @Test
    void aCrashOfTheConverterIsAFailureOfThisFileOnly() throws Exception {
        try (MorphEngine engine = engine("crash")) {
            MorphException e = failure(engine, request(LIMITS));
            assertEquals(ErrorCode.CONVERSION_FAILED, e.code());
            assertTrue(e.getMessage().contains("falha no conversor"), e.getMessage());
        }
    }

    @Test
    void whatTheChildPrintsIsIgnored() throws Exception {
        try (MorphEngine engine = engine("noisy")) {
            engine.convert(request(LIMITS));
        }
        assertArrayEquals(FakeProvider.JPEG_BYTES, Files.readAllBytes(out.resolve("photo.jpg")));
    }

    @Test
    void anythingButTheProtocolInTheAnswersEndsTheConversion() throws Exception {
        try (MorphEngine engine = engine("garbage")) {
            assertEquals(ErrorCode.INTERNAL_ERROR, failure(engine, request(LIMITS)).code());
        }
        assertFalse(Files.exists(out));
    }

    @Test
    void outputsOutsideTheWorkDirectoryAreRefusedOnBothSides() throws Exception {
        try (MorphEngine engine = engine("escape")) {
            assertEquals(ErrorCode.OUTPUT_VERIFICATION_FAILED, failure(engine, request(LIMITS)).code());
        }
        try (MorphEngine engine = engine("forged-name")) {
            assertEquals(ErrorCode.INTERNAL_ERROR, failure(engine, request(LIMITS)).code());
        }
        assertFalse(Files.exists(out));
    }

    @Test
    void outputsAreReReadInTheChild() throws Exception {
        try (MorphEngine engine = engine("bad-check")) {
            assertEquals(ErrorCode.OUTPUT_VERIFICATION_FAILED, failure(engine, request(LIMITS)).code());
        }
        assertFalse(Files.exists(out));
    }

    @Test
    void temporaryFilesOfLibrariesDieWithTheConversion() throws Exception {
        try (MorphEngine engine = engine("temp-file")) {
            engine.convert(request(LIMITS));
            assertEquals(List.of("owner.lock"), filesUnder(work));
        }
    }

    /** What happens when the engine's process dies: its end of the pipe closes, and the child must not linger. */
    @Test
    void aChildWhoseEngineIsGoneEndsByItself() throws Exception {
        Path directory = Files.createDirectories(temp.resolve("orphan"));
        Files.createFile(directory.resolve(WorkerProtocol.ANSWERS));
        Process child = new ProcessBuilder(command("hang")).redirectError(Redirect.DISCARD).start();
        try {
            DataOutputStream requests = new DataOutputStream(child.getOutputStream());
            WorkerProtocol.write(requests, new WorkerProtocol.Request("fake", StandardFormats.PNG.id(),
                    StandardFormats.JPEG.id(), List.of(new WorkerProtocol.Input(input, StandardFormats.PNG.id(),
                            Files.size(input))), Map.of(), LIMITS, directory));
            TimeUnit.MILLISECONDS.sleep(500);
            assertTrue(child.isAlive(), "busy converting");
            requests.close();
            assertTrue(child.waitFor(10, TimeUnit.SECONDS), "still running for nobody");
            assertEquals(IsolatedWorker.ABANDONED, child.exitValue());
        } finally {
            child.destroyForcibly();
        }
    }

    private MorphEngine engine(String mode) throws IOException {
        Isolation isolation = Isolation.childProcess(java(), System.getProperty("java.class.path"),
                FakeWorkerMain.class.getName(), List.of("-Dmorph.fake=" + mode, "-XX:+ExitOnOutOfMemoryError"));
        return new MorphEngine(new EngineConfig(work, 1, Duration.ofMillis(300), LIMITS, isolation),
                List.of(FakeProvider.pngToJpeg(FakeProvider::writeJpeg)));
    }

    private static List<String> command(String mode) {
        return List.of(java().toString(), "-Dmorph.fake=" + mode, "-cp", System.getProperty("java.class.path"),
                FakeWorkerMain.class.getName());
    }

    private static Path java() {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        return Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
    }

    private ConversionRequest request(ResourceLimits limits) {
        return new ConversionRequest(List.of(InputFile.of(input)), FormatId.of("jpeg"), ConversionOptions.NONE,
                new OutputSpec(out, "photo", null, ConflictPolicy.FAIL), limits);
    }

    private static MorphException failure(MorphEngine engine, ConversionRequest request) {
        return assertThrows(MorphException.class, () -> engine.convert(request));
    }

    /** Every child of the test JVM is one of ours. (Windows does not tell command lines apart.) */
    private static Stream<ProcessHandle> children() {
        return ProcessHandle.current().children().filter(ProcessHandle::isAlive);
    }

    private static List<String> filesUnder(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(directory)) {
            return walk.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).sorted().toList();
        }
    }
}
