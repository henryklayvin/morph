package io.github.henryklayvin.morph.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * What stays on disk when Morph does not end on its own: Ctrl+C and the death of the process, on real processes.
 * Temporary files are copies of personal documents, so "nothing is left behind" is part of the privacy promise.
 */
@Timeout(180)
class InterruptionTest {

    private static final Path FIXTURES = Path.of("..", "test-fixtures");
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    /** 128 + SIGINT, which the JVM also uses for Ctrl+C on Windows. */
    private static final int INTERRUPTED = 130;
    private static final int BATCH = 60;
    private static final int PAGES = 3;
    private static final byte[] PNG_END = HexFormat.of().parseHex("0000000049454e44ae426082");

    private final List<Child> children = new ArrayList<>();

    @TempDir
    Path temp;

    private Path javaTemp;
    private Path results;

    @BeforeEach
    void directories() throws IOException {
        javaTemp = Files.createDirectory(temp.resolve("java-tmp"));
        results = Files.createDirectory(temp.resolve("results"));
    }

    @AfterEach
    void killLeftovers() {
        children.forEach(Child::destroy);
    }

    @Test
    void ctrlCDuringAConversionLeavesNothingTemporaryOrPartial() throws Exception {
        Child morph = startLongConversion();
        await(morph, "a conversion in progress with results already delivered",
                () -> !files(results).isEmpty() && !files(javaTemp).isEmpty());

        morph.interrupt();

        assertEquals(INTERRUPTED, morph.exitCode(), morph.output());
        assertEquals(List.of(), leftovers(javaTemp));
        List<Path> delivered = files(results);
        assertTrue(delivered.size() < BATCH * PAGES, "the batch must have been cut short");
        for (Path file : delivered) {
            assertTrue(file.toString().endsWith(".png"), file.toString());
            assertTrue(isCompletePng(file), file.toString());
        }
    }

    @Test
    void ctrlCStopsMorphWebAndErasesTheUploads() throws Exception {
        Child morph = start("web", "--no-browser");
        CompletableFuture<Integer> exit = morph.exit().onExit().thenApply(Process::exitValue);
        try (WebSession web = new WebSession(morph::output, exit)) {
            web.upload("private.png", Files.readAllBytes(FIXTURES.resolve("screenshot.png")));
            assertTrue(files(javaTemp).size() > 1, "the upload and the lock must be on disk");

            morph.interrupt();

            assertEquals(INTERRUPTED, morph.exitCode(), morph.output());
            exit.get(10, TimeUnit.SECONDS); // or closing the session could try to talk to a process that is gone
        }
        assertEquals(List.of(), leftovers(javaTemp));
    }

    @Test
    void theNextRunErasesWhatAKilledProcessLeftBehind() throws Exception {
        Child morph = startLongConversion();
        await(morph, "a conversion running in a child process",
                () -> files(javaTemp).size() > 1 && morph.morph().descendants().findAny().isPresent());
        List<ProcessHandle> converting = morph.morph().descendants().toList();

        morph.kill();

        assertNotEquals(0, morph.exitCode());
        // The children notice that their engine is gone and end without being told.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (converting.stream().anyMatch(ProcessHandle::isAlive) && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }
        assertEquals(List.of(), converting.stream().filter(ProcessHandle::isAlive).toList(), "orphans");
        // Proves the clean-up below has something to do: a killed process cannot erase anything.
        assertTrue(files(javaTemp).size() > 0, "expected leftovers");

        Child next = start("convert", FIXTURES.resolve("screenshot.png").toString(), "--to", "jpeg", "--dir",
                temp.resolve("next").toString());
        assertEquals(0, next.exitCode(), next.output());
        assertEquals(List.of(), leftovers(javaTemp));
    }

    /**
     * Each run erases what dead processes left behind, so it must recognise the live ones. The temporary directory is
     * reached through a symbolic link because that is the normal case on macOS ({@code /var}), where this failed.
     */
    @Test
    void anotherRunNeverErasesTheFilesOfAProcessStillRunning() throws Exception {
        try {
            javaTemp = Files.createSymbolicLink(temp.resolve("link"), javaTemp);
        } catch (IOException | UnsupportedOperationException e) {
            // Accounts without the privilege (usual on Windows) still check the plain directory.
        }
        Child server = start("web", "--no-browser");
        CompletableFuture<Integer> exit = server.exit().onExit().thenApply(Process::exitValue);
        try (WebSession web = new WebSession(server::output, exit)) {
            web.upload("private.png", Files.readAllBytes(FIXTURES.resolve("screenshot.png")));
            List<Path> held = files(javaTemp.toRealPath());

            // Twice: the first run must neither erase anything nor leave the server looking dead to the second.
            for (String name : List.of("first", "second")) {
                Child other = start("convert", FIXTURES.resolve("screenshot.png").toString(), "--to", "jpeg", "--dir",
                        temp.resolve(name).toString());
                assertEquals(0, other.exitCode(), other.output());
            }

            assertTrue(files(javaTemp.toRealPath()).containsAll(held), "files of the running server were erased");
            web.convert("a.png", Files.readAllBytes(FIXTURES.resolve("screenshot.png")), "jpeg", Map.of());
            assertEquals(0, web.shutdown());
        }
    }

    private Child startLongConversion() throws Exception {
        Path inputs = Files.createDirectory(temp.resolve("inputs"));
        List<String> args = new ArrayList<>(List.of("convert"));
        for (int i = 0; i < BATCH; i++) {
            args.add(Files.copy(FIXTURES.resolve("document-3-pages.pdf"), inputs.resolve("doc-" + i + ".pdf"))
                    .toString());
        }
        args.addAll(List.of("--to", "png", "--dir", results.toString(), "-O", "dpi=300"));
        return start(args.toArray(String[]::new));
    }

    /** Starts the real CLI in its own JVM, with a temporary directory that only it uses. */
    private Child start(String... args) throws Exception {
        List<String> jvm = new ArrayList<>(List.of("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true",
                "-Djava.io.tmpdir=" + javaTemp, "-cp", System.getProperty("java.class.path"), Main.class.getName()));
        jvm.addAll(Arrays.asList(args));
        Path argumentFile = Files.createTempFile(temp, "args-", ".txt");
        Files.write(argumentFile, jvm.stream().map(a -> '"' + a.replace("\\", "\\\\") + '"').toList(),
                Charset.forName(System.getProperty("native.encoding")));
        String java = Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java").toString();
        Path out = Files.createTempFile(temp, "out-", ".txt");
        Path err = Files.createTempFile(temp, "err-", ".txt");

        Child child;
        if (WINDOWS) {
            // A console of its own is what makes Ctrl+C reach Morph without reaching the build; Java cannot ask
            // for one, so a script starts Morph, prints its process id and ends with its exit code.
            Process script = powershell("windows-start.ps1", "-Java", java, "-ArgumentFile", argumentFile.toString(),
                    "-Out", out.toString(), "-Err", err.toString()).start();
            BufferedReader lines = script.inputReader(StandardCharsets.US_ASCII);
            String id = lines.readLine();
            if (id == null) {
                throw new AssertionError("Could not start Morph: "
                        + new String(script.getErrorStream().readAllBytes(), Charset.defaultCharset()));
            }
            child = new Child(ProcessHandle.of(Long.parseLong(id.strip())).orElseThrow(), script, out, err);
        } else {
            Process process = new ProcessBuilder(java, "@" + argumentFile)
                    .redirectOutput(out.toFile()).redirectError(err.toFile()).start();
            child = new Child(process.toHandle(), process, out, err);
        }
        children.add(child);
        return child;
    }

    /**
     * @param morph the Morph process itself
     * @param exit  a process whose exit code is Morph's: Morph, or on Windows the script that started it
     */
    private record Child(ProcessHandle morph, Process exit, Path out, Path err) {

        /** Exactly what pressing Ctrl+C in its terminal does. */
        void interrupt() throws Exception {
            ProcessBuilder signal = WINDOWS
                    ? powershell("windows-ctrl-c.ps1", "-ProcessId", Long.toString(morph.pid()))
                    // Has no effect if the build itself was started ignoring SIGINT, as shell background jobs are.
                    : new ProcessBuilder("kill", "-INT", Long.toString(morph.pid()));
            Process sender = signal.redirectErrorStream(true).start();
            String said = new String(sender.getInputStream().readAllBytes(), Charset.defaultCharset());
            assertEquals(0, sender.waitFor(), said);
        }

        /** Ends the process without giving it a chance to react, like a crash. */
        void kill() throws Exception {
            assertTrue(morph.destroyForcibly(), "could not kill Morph");
        }

        int exitCode() throws Exception {
            assertTrue(exit.waitFor(90, TimeUnit.SECONDS), () -> "Morph did not end: " + output());
            return exit.exitValue();
        }

        String output() {
            try {
                return new String(Files.readAllBytes(out), StandardCharsets.UTF_8)
                        + new String(Files.readAllBytes(err), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        void destroy() {
            morph.destroyForcibly();
            exit.destroyForcibly();
        }
    }

    private static ProcessBuilder powershell(String script, String... arguments) throws URISyntaxException {
        Path file = Path.of(InterruptionTest.class.getResource("/interruption/" + script).toURI());
        List<String> command = new ArrayList<>(List.of("powershell.exe", "-NoProfile", "-NonInteractive",
                "-ExecutionPolicy", "RemoteSigned", "-File", file.toString()));
        command.addAll(Arrays.asList(arguments));
        return new ProcessBuilder(command);
    }

    private static void await(Child child, String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean()) {
            assertTrue(child.morph().isAlive(), () -> "Morph ended before there was " + what + ": " + child.output());
            assertTrue(System.nanoTime() < deadline, () -> "Timed out waiting for " + what + ": " + child.output());
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    /**
     * Everything still in the temporary directory. Windows refuses to delete the WebP library while it is loaded, so
     * its copy stays until a later run (see WebpEncoder); it is code, not anybody's data.
     */
    private static List<String> leftovers(Path directory) throws IOException {
        try (Stream<Path> list = Files.list(directory)) {
            return list.map(p -> p.getFileName().toString())
                    .filter(name -> !(WINDOWS && name.startsWith("webp4j-") && name.endsWith(".dll")))
                    .toList();
        }
    }

    /** Every regular file below a directory that another process is changing at this moment. */
    private static List<Path> files(Path directory) {
        List<Path> found = new ArrayList<>();
        collect(directory.toFile(), found);
        return found;
    }

    private static void collect(java.io.File directory, List<Path> found) {
        java.io.File[] children = directory.listFiles(); // null when it vanished in the meantime
        for (java.io.File child : children == null ? new java.io.File[0] : children) {
            if (child.isDirectory()) {
                collect(child, found);
            } else {
                found.add(child.toPath());
            }
        }
    }

    private static boolean isCompletePng(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        return bytes.length > PNG_END.length
                && Arrays.equals(bytes, bytes.length - PNG_END.length, bytes.length, PNG_END, 0, PNG_END.length);
    }
}
