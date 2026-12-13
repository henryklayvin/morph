package io.github.henryklayvin.morph.engine;

import io.github.henryklayvin.morph.contracts.CancellationToken;
import io.github.henryklayvin.morph.contracts.ConversionPlan;
import io.github.henryklayvin.morph.contracts.ConversionProvider;
import io.github.henryklayvin.morph.contracts.ErrorCode;
import io.github.henryklayvin.morph.contracts.MorphException;
import io.github.henryklayvin.morph.contracts.ProducedOutput;
import io.github.henryklayvin.morph.contracts.SourceFile;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Answer;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Done;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Failed;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Output;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Progress;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Violation;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Warning;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs each conversion in a new JVM, which is the only way to stop a decoder that ignores cancellation, to bound its
 * memory with the operating system, and to survive a crash in native code (docs/adr/0015).
 *
 * <p>The child gets its own heap, the work directory as its temporary directory, and nothing else of this process.
 * Cancellation and timeouts kill it; the child ends by itself when this process dies.
 */
final class ChildProcessRunner implements ProviderRunner {

    /** Exit status of a JVM started with -XX:+ExitOnOutOfMemoryError. */
    static final int OUT_OF_MEMORY = 3;
    /** The child re-read its outputs itself; decoding them again here would bring the risk back. */
    private static final ProducedOutput.OutputCheck VERIFIED_BY_THE_CHILD = file -> { };

    private final Isolation isolation;

    ChildProcessRunner(Isolation isolation) {
        this.isolation = isolation;
    }

    @Override
    public List<ProducedOutput> run(ConversionProvider provider, ConversionPlan plan, JobContext context)
            throws MorphException {
        CancellationToken cancellation = context.cancellation();
        cancellation.throwIfCancelled();
        Path answers = context.workDirectory().resolve(WorkerProtocol.ANSWERS);
        try {
            Files.createFile(answers);
        } catch (IOException e) {
            throw new MorphException(ErrorCode.INTERNAL_ERROR, "Falha ao preparar a área temporária.", e);
        }
        Process process = start(plan, context.workDirectory());
        try (CancellationToken.Registration kill = cancellation.onCancel(() -> destroy(process))) {
            return talk(process, answers, provider, plan, context);
        } finally {
            destroy(process);
        }
    }

    private Process start(ConversionPlan plan, Path workDirectory) throws MorphException {
        List<String> command = new ArrayList<>(isolation.sandbox().prefix());
        command.addAll(List.of(isolation.java().toString(),
                "-Xmx" + (Isolation.heapFor(plan.request().limits()) >> 20) + "m",
                // Libraries that create temporary files do so in the work directory, erased with it.
                "-Djava.io.tmpdir=" + workDirectory));
        command.addAll(isolation.jvmOptions());
        command.addAll(List.of("-cp", isolation.classPath(), isolation.mainClass()));
        try {
            // No logs: what a library prints may quote the document (docs/adr/0011).
            return new ProcessBuilder(command).redirectOutput(Redirect.DISCARD).redirectError(Redirect.DISCARD)
                    .start();
        } catch (IOException e) {
            throw new MorphException(ErrorCode.INTERNAL_ERROR, "Não foi possível iniciar o processo de conversão.",
                    e);
        }
    }

    private static List<ProducedOutput> talk(Process process, Path answerFile, ConversionProvider provider,
            ConversionPlan plan, JobContext context) throws MorphException {
        Path workDirectory = context.workDirectory();
        List<ProducedOutput> outputs = new ArrayList<>();
        int warnings = 0;
        try (DataOutputStream requests = new DataOutputStream(new BufferedOutputStream(process.getOutputStream()));
                DataInputStream answers = new DataInputStream(new BufferedInputStream(
                        new Following(FileChannel.open(answerFile, StandardOpenOption.READ), process)))) {
            WorkerProtocol.write(requests, request(provider, plan, workDirectory));
            while (true) {
                Answer answer = WorkerProtocol.readAnswer(answers);
                switch (answer) {
                    case Progress p -> context.progress(p.fraction());
                    case Warning w -> {
                        if (++warnings <= WorkerProtocol.MAX_WARNINGS) {
                            context.warn(w.message());
                        }
                    }
                    case Output o -> {
                        if (outputs.size() >= WorkerProtocol.MAX_OUTPUTS) {
                            throw new Violation("Too many outputs");
                        }
                        outputs.add(new ProducedOutput(inside(workDirectory, o.name()), o.properties(),
                                VERIFIED_BY_THE_CHILD));
                    }
                    case Done d -> {
                        requests.close(); // the child ends by itself once its input closes
                        awaitExit(process);
                        return outputs;
                    }
                    case Failed f -> throw new MorphException(f.code(), f.message());
                }
            }
        } catch (Violation e) {
            context.cancellation().throwIfCancelled();
            // The JVM may announce its own death on the output; what matters then is why it died.
            if (exitStatus(process, 2) == OUT_OF_MEMORY) {
                throw outOfMemory();
            }
            throw new MorphException(ErrorCode.INTERNAL_ERROR,
                    "O processo de conversão respondeu de forma inesperada.", e);
        } catch (IOException e) {
            throw ended(process, context);
        }
    }

    private static WorkerProtocol.Request request(ConversionProvider provider, ConversionPlan plan,
            Path workDirectory) {
        List<WorkerProtocol.Input> inputs = new ArrayList<>();
        for (SourceFile source : plan.sources()) {
            inputs.add(new WorkerProtocol.Input(source.path().toAbsolutePath(), source.format().id(),
                    source.size()));
        }
        return new WorkerProtocol.Request(provider.descriptor().id(), plan.capability().source(),
                plan.capability().target(), inputs, plan.request().options().values(), plan.request().limits(),
                workDirectory);
    }

    /** The child names a file; it may only be a plain name, and the engine decides where that is. */
    private static Path inside(Path workDirectory, String name) throws Violation {
        try {
            Path file = Path.of(name);
            if (file.getNameCount() != 1 || file.isAbsolute() || name.equals(".") || name.equals("..")) {
                throw new Violation("Output outside the work directory");
            }
            return workDirectory.resolve(file);
        } catch (InvalidPathException e) {
            throw new Violation("Invalid output name");
        }
    }

    /** The answers stopped before the end: the child was killed, ran out of memory or crashed. */
    private static MorphException ended(Process process, JobContext context) throws MorphException {
        context.cancellation().throwIfCancelled();
        if (exitStatus(process, 10) == OUT_OF_MEMORY) {
            return outOfMemory();
        }
        context.cancellation().throwIfCancelled();
        return new MorphException(ErrorCode.CONVERSION_FAILED,
                "A conversão foi interrompida por uma falha no conversor. O arquivo pode estar corrompido ou usar um "
                        + "recurso não suportado.");
    }

    /**
     * Reads what the child appends to a file, as it appends it, and ends where the child ended. A cancellation
     * interrupts this thread, which closes the channel; the reader then sees the end.
     */
    private static final class Following extends InputStream {
        private final FileChannel channel;
        private final Process process;

        Following(FileChannel channel, Process process) {
            this.channel = channel;
            this.process = process;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) == -1 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            while (true) {
                // Looked at before reading, so that whatever was written before the end is still read.
                boolean ended = !process.isAlive();
                int read = channel.read(ByteBuffer.wrap(buffer, offset, length));
                if (read > 0) {
                    return read;
                }
                if (ended) {
                    return -1;
                }
                try {
                    TimeUnit.MILLISECONDS.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
            }
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    /** @return the exit status, or -1 if the child is still running after {@code seconds} */
    private static int exitStatus(Process process, int seconds) {
        try {
            return process.waitFor(seconds, TimeUnit.SECONDS) ? process.exitValue() : -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    private static MorphException outOfMemory() {
        return new MorphException(ErrorCode.RESOURCE_LIMIT_EXCEEDED,
                "Memória insuficiente para converter este arquivo.");
    }

    /**
     * Kills the child and waits for it: until it is gone Windows keeps its files open, and the work directory could
     * not be erased.
     */
    private static void destroy(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        awaitExit(process);
    }

    /** Bounded, and not cut short by the interruption that cancellation sends to this very thread. */
    private static void awaitExit(Process process) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean interrupted = false;
        while (process.isAlive() && System.nanoTime() < deadline) {
            try {
                process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
