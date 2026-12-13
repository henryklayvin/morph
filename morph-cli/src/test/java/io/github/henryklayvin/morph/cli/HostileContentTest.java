package io.github.henryklayvin.morph.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Files can point outside themselves: XML entities in embedded XMP metadata (XXE), links, actions, external streams
 * and remote fonts in a PDF. Converting must not follow any of them, neither to the network nor to local files.
 *
 * <p>Each trap is first shown to work: a permissive XML parser reading the same metadata does reach both the network
 * and the local file, and the instruments see it. Then the real conversions must leave no trace.
 */
@Timeout(120)
class HostileContentTest {

    private static final Path FIXTURES = Path.of("..", "test-fixtures");
    private static final String SECRET = "private-content-that-must-stay-put";

    @TempDir
    Path temp;

    private Path secret;
    private String xmp;

    @BeforeEach
    void traps() throws IOException {
        DnsRecorder.LOOKUPS.clear();
        secret = Files.writeString(temp.resolve("secret.txt"), SECRET);
        // The local entity comes first: a vulnerable parser reads the file, then fails on the remote one.
        xmp = """
                <?xml version="1.0"?>
                <!DOCTYPE x [
                  <!ENTITY local SYSTEM "%s">
                  <!ENTITY remote SYSTEM "http://xmp-entity.invalid/x">
                ]>
                <x:xmpmeta xmlns:x="adobe:ns:meta/">&local;&remote;</x:xmpmeta>
                """.formatted(secret.toUri());
    }

    @Test
    void theTrapsWorkOnAParserThatFollowsEntities() throws Exception {
        Trace trace = watch(() -> {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://xml.org/sax/features/external-general-entities", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "all");
            assertThrows(Exception.class, () -> factory.newDocumentBuilder()
                    .parse(new ByteArrayInputStream(xmp.getBytes(StandardCharsets.UTF_8))));
        });
        assertTrue(trace.readSecret(), "the file read must be visible to the recorder");
        assertEquals(List.of("xmp-entity.invalid"), trace.lookups());
    }

    @Test
    void imagesWithHostileMetadataReachForNothing() throws Exception {
        Path jpeg = Files.write(temp.resolve("xmp.jpg"),
                jpegWithXmp(Files.readAllBytes(FIXTURES.resolve("quadrants.jpg")), xmp));
        Path png = Files.write(temp.resolve("xmp.png"),
                pngWithXmp(Files.readAllBytes(FIXTURES.resolve("screenshot.png")), xmp));
        Trace trace = watch(() -> {
            for (String target : List.of("png", "webp", "pdf")) {
                convert(jpeg, target);
            }
            for (String target : List.of("jpeg", "webp", "pdf")) {
                convert(png, target);
            }
        });
        trace.assertClean(6);
    }

    @Test
    void aPdfFullOfExternalReferencesReachesForNothing() throws Exception {
        Path pdf = Files.write(temp.resolve("references.pdf"), pdfWithExternalReferences(xmp));
        Trace trace = watch(() -> {
            convert(pdf, "png");
            convert(pdf, "jpeg");
        });
        trace.assertClean(2);
    }

    private void convert(Path input, String target) {
        Path out = temp.resolve(input.getFileName() + "-" + target);
        Cli cli = Cli.run("convert", input.toString(), "--to", target, "--dir", out.toString());
        assertEquals(0, cli.exit(), input.getFileName() + " to " + target + ": " + cli.err());
        // The secret must not have been copied into a result either.
        try (var files = Files.list(out)) {
            for (Path file : files.toList()) {
                assertFalse(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1).contains(SECRET));
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    // ---- instruments ----

    @FunctionalInterface
    private interface Action {
        void run() throws Exception;
    }

    /** @param children conversions that ran, and were observed, in child processes */
    private record Trace(boolean readSecret, List<String> lookups, List<String> sockets, int children) {
        void assertClean(int conversions) {
            assertEquals(conversions, children, "every conversion must have been observed");
            assertFalse(readSecret, "a local file named inside the document was read");
            assertEquals(List.of(), lookups, "names were looked up");
            assertEquals(List.of(), sockets, "connections were attempted");
        }
    }

    /** In this JVM and in the children that convert. */
    private Trace watch(Action action) throws Exception {
        Path file = temp.resolve("trace.jfr");
        List<RecordedEvent> events;
        List<String> lookups;
        int children;
        try (ChildObservation observation = new ChildObservation(temp.resolve("observation"))) {
            try (Recording recording = new Recording()) {
                for (String event : List.of("jdk.FileRead", "jdk.SocketRead", "jdk.SocketWrite")) {
                    recording.enable(event).withThreshold(Duration.ZERO);
                }
                recording.start();
                action.run();
                recording.stop();
                recording.dump(file);
            }
            events = new ArrayList<>(RecordingFile.readAllEvents(file));
            events.addAll(observation.events());
            lookups = new ArrayList<>(DnsRecorder.LOOKUPS);
            lookups.addAll(observation.lookups());
            children = observation.children();
        }
        boolean readSecret = false;
        List<String> sockets = new ArrayList<>();
        for (RecordedEvent event : events) {
            String name = event.getEventType().getName();
            if (name.equals("jdk.FileRead") && secret.toString().equals(event.getString("path"))) {
                readSecret = true;
            } else if (name.startsWith("jdk.Socket")) {
                sockets.add(event.getString("host") + " " + event.getString("address"));
            }
        }
        Files.delete(file);
        return new Trace(readSecret, lookups, sockets, children);
    }

    // ---- hostile files ----

    /** XMP goes in an APP1 segment right after the start of image. */
    private static byte[] jpegWithXmp(byte[] jpeg, String xml) {
        byte[] payload = ("http://ns.adobe.com/xap/1.0/\0" + xml).getBytes(StandardCharsets.UTF_8);
        ByteBuffer segment = ByteBuffer.allocate(4 + payload.length).putShort((short) 0xFFE1)
                .putShort((short) (2 + payload.length)).put(payload);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        out.writeBytes(segment.array());
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    /** XMP goes in an iTXt chunk, placed right after the header chunk. */
    private static byte[] pngWithXmp(byte[] png, String xml) {
        byte[] type = "iTXt".getBytes(StandardCharsets.US_ASCII);
        byte[] data = ("XML:com.adobe.xmp\0\0\0\0\0" + xml).getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        crc.update(type);
        crc.update(data);
        ByteBuffer chunk = ByteBuffer.allocate(12 + data.length).putInt(data.length).put(type).put(data)
                .putInt((int) crc.getValue());
        int afterHeader = 8 + 4 + 4 + 13 + 4;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(png, 0, afterHeader);
        out.writeBytes(chunk.array());
        out.write(png, afterHeader, png.length - afterHeader);
        return out.toByteArray();
    }

    /**
     * Metadata with the same entities, an action on opening, a link to a remote document, an image and a font whose
     * data are said to live at a URL.
     */
    private static byte[] pdfWithExternalReferences(String xml) {
        List<String> objects = List.of(
                "<< /Type /Catalog /Pages 2 0 R /Metadata 6 0 R /OpenAction 7 0 R >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] /Contents 4 0 R /Annots [9 0 R]"
                        + " /Resources << /XObject << /Im1 5 0 R >> /Font << /F1 8 0 R >> >> >>",
                stream("", "BT /F1 12 Tf 20 150 Td (Morph) Tj ET q 50 0 0 50 10 10 cm /Im1 Do Q"),
                stream(" /Type /XObject /Subtype /Image /Width 1 /Height 1 /ColorSpace /DeviceRGB"
                        + " /BitsPerComponent 8 /F << /FS /URL /F (http://pdf-image.invalid/i) >>", "ÿ\u0000\u0000"),
                stream(" /Type /Metadata /Subtype /XML", xml),
                "<< /S /URI /URI (http://pdf-open-action.invalid/) /Next << /S /Launch /F (calc.exe) >> >>",
                "<< /Type /Font /Subtype /TrueType /BaseFont /RemoteFont /FontDescriptor 10 0 R >>",
                "<< /Type /Annot /Subtype /Link /Rect [0 0 200 200]"
                        + " /A << /S /GoToR /F << /FS /URL /F (http://pdf-goto.invalid/d.pdf) >> /D [0 /Fit] >> >>",
                "<< /Type /FontDescriptor /FontName /RemoteFont /Flags 32 /FontBBox [0 0 1000 1000] /ItalicAngle 0"
                        + " /Ascent 900 /Descent -100 /CapHeight 700 /StemV 80 /FontFile2 11 0 R >>",
                stream(" /F << /FS /URL /F (http://pdf-font.invalid/f.ttf) >>", ""));
        StringBuilder pdf = new StringBuilder("%PDF-1.7\n%âãÏÓ\n");
        List<Integer> offsets = new ArrayList<>();
        for (int i = 0; i < objects.size(); i++) {
            offsets.add(pdf.length());
            pdf.append(i + 1).append(" 0 obj\n").append(objects.get(i)).append("\nendobj\n");
        }
        int xref = pdf.length();
        pdf.append("xref\n0 ").append(objects.size() + 1).append("\n0000000000 65535 f \n");
        offsets.forEach(offset -> pdf.append("%010d 00000 n \n".formatted(offset)));
        pdf.append("trailer\n<< /Size ").append(objects.size() + 1).append(" /Root 1 0 R >>\nstartxref\n")
                .append(xref).append("\n%%EOF\n");
        return pdf.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /** One byte per character, as in the rest of the file, so the length is right. */
    private static String stream(String dictionary, String data) {
        String bytes = new String(data.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        return "<<" + dictionary + " /Length " + bytes.length() + " >>\nstream\n" + bytes + "\nendstream";
    }
}
