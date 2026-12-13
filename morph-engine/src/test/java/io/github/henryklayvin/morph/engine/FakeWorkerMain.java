package io.github.henryklayvin.morph.engine;

import io.github.henryklayvin.morph.contracts.ProducedOutput;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Done;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Output;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A child process that misbehaves on purpose, chosen with {@code -Dmorph.fake=<mode>}: everything a hostile file
 * could make a real converter do.
 */
public final class FakeWorkerMain {

    private FakeWorkerMain() {
    }

    public static void main(String[] args) throws Exception {
        String mode = System.getProperty("morph.fake", "ok");
        if (mode.equals("forged-name")) {
            // Talks the protocol by itself, as code that took over the child could.
            Path work = WorkerProtocol.readRequest(new DataInputStream(System.in)).workDirectory();
            try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(
                    work.resolve(WorkerProtocol.ANSWERS), StandardOpenOption.APPEND))) {
                WorkerProtocol.write(out, new Output("../../outside.jpg", Map.of()));
                WorkerProtocol.write(out, new Done());
            }
            System.exit(0);
        }
        FakeProvider provider = FakeProvider.pngToJpeg(context -> switch (mode) {
            case "ok" -> {
                context.progress(0.5);
                context.warn("aviso\u0007 com controle");
                List<ProducedOutput> outputs = new ArrayList<>(FakeProvider.writeJpeg(context));
                yield List.of(new ProducedOutput(outputs.getFirst().file(),
                        Map.of("tmpdir", System.getProperty("java.io.tmpdir")), file -> { }));
            }
            case "hang" -> {
                while (true) {
                    try {
                        Thread.sleep(60_000);
                    } catch (InterruptedException ignored) {
                        // A decoder stuck in a loop does not listen either.
                    }
                }
            }
            case "oom" -> {
                List<byte[]> hoard = new ArrayList<>();
                while (true) {
                    hoard.add(new byte[8 << 20]);
                }
            }
            case "crash" -> {
                Runtime.getRuntime().halt(134); // what a segmentation fault in native code looks like
                yield List.of();
            }
            case "garbage" -> {
                // Code that took over the child can write anything where the answers go.
                Files.writeString(context.workDirectory().resolve(WorkerProtocol.ANSWERS), "not the protocol",
                        StandardOpenOption.APPEND);
                yield FakeProvider.writeJpeg(context);
            }
            case "noisy" -> {
                // What the JVM and native libraries may print, straight to the descriptors.
                for (FileDescriptor descriptor : List.of(FileDescriptor.out, FileDescriptor.err)) {
                    FileOutputStream stream = new FileOutputStream(descriptor);
                    stream.write("Started recording 1. Warning: something\n".getBytes(StandardCharsets.UTF_8));
                    stream.flush();
                }
                yield FakeProvider.writeJpeg(context);
            }
            case "escape" -> {
                Path outside = Files.write(context.workDirectory().resolveSibling("outside.jpg"),
                        FakeProvider.JPEG_BYTES);
                yield List.of(new ProducedOutput(outside, Map.of(), file -> { }));
            }
            case "bad-check" -> List.of(new ProducedOutput(FakeProvider.writeJpeg(context).getFirst().file(),
                    Map.of(), file -> {
                        throw new IllegalStateException("decoder failed on the output");
                    }));
            case "network" -> {
                // What code that took over the child would try: reach something, here the test's own listener.
                String outcome;
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                            Integer.getInteger("morph.fake.port")), 3000);
                    socket.getOutputStream().write(1);
                    outcome = "connected";
                } catch (IOException e) {
                    outcome = "blocked";
                }
                context.warn(outcome);
                yield FakeProvider.writeJpeg(context);
            }
            case "temp-file" -> {
                Files.writeString(Files.createTempFile("library-", ".tmp"), "spooled by a library");
                yield FakeProvider.writeJpeg(context);
            }
            default -> throw new IllegalArgumentException(mode);
        });
        System.exit(IsolatedWorker.serve(List.of(provider), System.in));
    }
}
