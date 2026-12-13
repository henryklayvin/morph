package io.github.henryklayvin.morph.cli;

import io.github.henryklayvin.morph.application.MorphRuntime;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/**
 * Conversions run in child processes, out of reach of the instruments inside the test JVM. While this is open, every
 * child records the same events in a flight recording of its own and writes its name lookups to a file, and the tests
 * read both. Without it the privacy tests would pass because they no longer saw the conversions.
 */
final class ChildObservation implements AutoCloseable {

    private static final String SETTINGS = """
            <?xml version="1.0" encoding="UTF-8"?>
            <configuration version="2.0">
              <event name="jdk.SocketRead"><setting name="enabled">true</setting>
                <setting name="threshold">0 ms</setting></event>
              <event name="jdk.SocketWrite"><setting name="enabled">true</setting>
                <setting name="threshold">0 ms</setting></event>
              <event name="jdk.FileRead"><setting name="enabled">true</setting>
                <setting name="threshold">0 ms</setting></event>
            </configuration>
            """;

    private final Path directory;
    private final Path lookups;

    ChildObservation(Path directory) throws IOException {
        this.directory = Files.createDirectories(directory);
        Path settings = Files.writeString(directory.resolve("observation.jfc"), SETTINGS);
        this.lookups = directory.resolve("lookups.txt");
        System.setProperty(MorphRuntime.WORKER_OPTIONS_PROPERTY, String.join("\n",
                "-XX:StartFlightRecording=filename=" + directory.resolve("child-%p.jfr") + ",settings=" + settings,
                "-D" + DnsRecorder.LOG_PROPERTY + "=" + lookups));
    }

    /** How many children ran: zero would mean that nothing was observed. */
    int children() throws IOException {
        return recordings().size();
    }

    List<RecordedEvent> events() throws IOException {
        List<RecordedEvent> events = new ArrayList<>();
        for (Path recording : recordings()) {
            events.addAll(RecordingFile.readAllEvents(recording));
        }
        return events;
    }

    List<String> lookups() throws IOException {
        return Files.exists(lookups) ? Files.readAllLines(lookups) : List.of();
    }

    @Override
    public void close() {
        System.clearProperty(MorphRuntime.WORKER_OPTIONS_PROPERTY);
    }

    private List<Path> recordings() throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(f -> f.getFileName().toString().endsWith(".jfr")).sorted().toList();
        }
    }
}
