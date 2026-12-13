package io.github.henryklayvin.morph.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.henryklayvin.morph.application.MorphRuntime;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Privacy as a test: while real conversions run, the JVM's own flight recorder lists every socket operation and a
 * custom resolver lists every name lookup, in the Morph process and in every child process that converts. Third-party
 * code is observed exactly like ours.
 */
@Timeout(180)
class LocalProcessingTest {

    private static final Path FIXTURES = Path.of("..", "test-fixtures");

    @TempDir
    Path temp;

    @BeforeEach
    void forgetLookups() {
        DnsRecorder.LOOKUPS.clear();
    }

    @FunctionalInterface
    private interface Action {
        void run() throws Exception;
    }

    /** What happened in the test JVM and in the children it started. */
    private record Observed(List<RecordedEvent> sockets, List<String> lookups, int children) {
    }

    @Test
    void theInstrumentsDetectNetworkActivity() throws Exception {
        assertThrows(UnknownHostException.class, () -> InetAddress.getByName("example.invalid"));
        assertEquals(List.of("example.invalid"), DnsRecorder.LOOKUPS);
        Observed observed = observe(() -> {
            try (WebSession web = new WebSession()) {
                web.shutdown();
            }
        });
        assertFalse(observed.sockets().isEmpty(), "loopback HTTP traffic must be visible to the recorder");
    }

    /** The same instruments, placed in a child exactly as in the ones that convert, see what it does. */
    @Test
    void theInstrumentsAlsoSeeInsideChildProcesses() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                ChildObservation children = new ChildObservation(temp.resolve("observation"))) {
            List<String> command = new ArrayList<>(List.of(MorphRuntime.childProcesses().java().toString()));
            command.addAll(MorphRuntime.childProcesses().jvmOptions());
            command.addAll(List.of("-cp", System.getProperty("java.class.path"), NetworkProbe.class.getName(),
                    Integer.toString(listener.getLocalPort())));
            Process child = new ProcessBuilder(command).inheritIO().start();
            try (Socket accepted = listener.accept()) {
                accepted.getOutputStream().write(1);
            }
            assertTrue(child.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue());
            assertEquals(1, children.children());
            assertEquals(List.of("probe.invalid"), children.lookups());
            assertTrue(sockets(children.events()).stream().anyMatch(e -> e.getInt("port") == listener.getLocalPort()));
        }
    }

    @Test
    void theLocalityRuleIsNotTooPermissive() throws Exception {
        assertTrue(isLocal("127.0.0.1", "127.0.0.1"));
        assertTrue(isLocal("localhost", "0:0:0:0:0:0:0:1"));
        assertTrue(isLocal("Unix domain socket", "[]"));
        assertFalse(isLocal("printer", "192.168.0.10"));
        assertFalse(isLocal("example.com", "93.184.215.14"));
        assertFalse(isLocal("localhost", "2606:2800:21f:cb07:6820:80da:af6b:8b2c"));
    }

    @Test
    void theCliOpensNoSocketAtAll() throws Exception {
        Observed observed = observe(() -> {
            assertEquals(0, Cli.run("convert", FIXTURES.resolve("screenshot.png").toString(),
                    FIXTURES.resolve("quadrants.jpg").toString(), "--to", "webp", "--dir", temp.toString()).exit());
            assertEquals(0, Cli.run("convert", FIXTURES.resolve("screenshot.png").toString(), "--to", "pdf", "--dir",
                    temp.toString()).exit());
            assertEquals(0, Cli.run("convert", FIXTURES.resolve("document-3-pages.pdf").toString(), "--to", "png",
                    "--dir", temp.toString(), "-O", "dpi=50").exit());
            Cli.run("formats");
            Cli.run("doctor");
        });
        assertEquals(4, observed.children(), "every conversion ran in a child that was observed");
        assertEquals(List.of(), observed.sockets().stream().map(LocalProcessingTest::remote).toList());
        assertEquals(List.of(), observed.lookups());
    }

    @Test
    void morphLocalTalksToLoopbackOnly() throws Exception {
        Observed observed = observe(() -> {
            try (WebSession web = new WebSession()) {
                web.convert("a.png", Files.readAllBytes(FIXTURES.resolve("screenshot.png")), "webp", Map.of());
                web.convert("a.png", Files.readAllBytes(FIXTURES.resolve("screenshot.png")), "pdf", Map.of());
                web.convert("a.pdf", Files.readAllBytes(FIXTURES.resolve("document-3-pages.pdf")), "jpeg",
                        Map.of("dpi", "50"));
                web.shutdown();
            }
        });
        assertEquals(3, observed.children());
        assertFalse(observed.sockets().isEmpty());
        for (RecordedEvent event : observed.sockets()) {
            assertTrue(isLocal(event.getString("host"), event.getString("address")), remote(event));
        }
        assertEquals(List.of(), observed.lookups());
    }

    private Observed observe(Action action) throws Exception {
        Path file = temp.resolve("network.jfr");
        try (ChildObservation children = new ChildObservation(temp.resolve("observation"))) {
            try (Recording recording = new Recording()) {
                recording.enable("jdk.SocketRead").withThreshold(Duration.ZERO);
                recording.enable("jdk.SocketWrite").withThreshold(Duration.ZERO);
                recording.start();
                action.run();
                recording.stop();
                recording.dump(file);
            }
            List<RecordedEvent> events = new ArrayList<>(sockets(RecordingFile.readAllEvents(file)));
            events.addAll(sockets(children.events()));
            List<String> lookups = new ArrayList<>(DnsRecorder.LOOKUPS);
            lookups.addAll(children.lookups());
            Files.delete(file);
            return new Observed(events, lookups, children.children());
        }
    }

    private static List<RecordedEvent> sockets(List<RecordedEvent> events) {
        return events.stream()
                .filter(e -> e.getEventType().getName().startsWith("jdk.Socket"))
                .filter(e -> e.hasField("address") && e.getString("address") != null)
                .toList();
    }

    /**
     * On Windows the JDK wakes its selectors up through a Unix domain socket, which the recorder names as such.
     * Those never leave the machine either.
     */
    private static boolean isLocal(String host, String address) throws UnknownHostException {
        return "Unix domain socket".equals(host) || InetAddress.getByName(address).isLoopbackAddress();
    }

    private static String remote(RecordedEvent event) {
        return event.getEventType().getName() + " " + event.getString("address") + ":" + event.getInt("port");
    }

    /** Started as a child process by the control test: one lookup, one loopback connection. */
    public static final class NetworkProbe {
        private NetworkProbe() {
        }

        public static void main(String[] args) throws Exception {
            try {
                InetAddress.getByName("probe.invalid");
            } catch (UnknownHostException expected) {
                // Refused by the recorder, which is the point.
            }
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), Integer.parseInt(args[0]))) {
                socket.getInputStream().read();
            }
            System.exit(0);
        }
    }
}
