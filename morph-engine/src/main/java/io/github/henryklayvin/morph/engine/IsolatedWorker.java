package io.github.henryklayvin.morph.engine;

import io.github.henryklayvin.morph.contracts.CancellationToken;
import io.github.henryklayvin.morph.contracts.Capability;
import io.github.henryklayvin.morph.contracts.ConversionContext;
import io.github.henryklayvin.morph.contracts.ConversionOptions;
import io.github.henryklayvin.morph.contracts.ConversionProvider;
import io.github.henryklayvin.morph.contracts.ErrorCode;
import io.github.henryklayvin.morph.contracts.FormatDescriptor;
import io.github.henryklayvin.morph.contracts.MorphException;
import io.github.henryklayvin.morph.contracts.ProducedOutput;
import io.github.henryklayvin.morph.contracts.ResolvedOptions;
import io.github.henryklayvin.morph.contracts.ResourceLimits;
import io.github.henryklayvin.morph.contracts.SourceFile;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Answer;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Done;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Failed;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Output;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Progress;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Request;
import io.github.henryklayvin.morph.engine.WorkerProtocol.Warning;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The child side of {@link ChildProcessRunner}: serves one conversion and ends. Started by the application's worker
 * entry point, which supplies the providers.
 */
public final class IsolatedWorker {

    /** The engine closed the input, which also happens when it dies: there is nobody left to answer to. */
    static final int ABANDONED = 4;

    /** Set before the last answer: from then on the engine closing the input is the normal end, not its death. */
    private static volatile boolean answered;

    private IsolatedWorker() {
    }

    /**
     * Reads the request from {@code requests}, converts, re-reads the outputs, and answers in the work directory.
     *
     * @return the exit status of the child process
     */
    public static int serve(List<ConversionProvider> providers, InputStream requests) {
        DataInputStream in = new DataInputStream(new BufferedInputStream(requests));
        Request request;
        try {
            request = WorkerProtocol.readRequest(in);
        } catch (IOException | RuntimeException e) {
            return 2;
        }
        endWithTheEngine(in);
        try (OutputStream answers = Files.newOutputStream(request.workDirectory().resolve(WorkerProtocol.ANSWERS),
                StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(answers));
            Answer last;
            try {
                for (ProducedOutput output : run(providers, request, out)) {
                    WorkerProtocol.write(out, new Output(output.file().getFileName().toString(),
                            output.properties()));
                }
                last = new Done();
            } catch (MorphException e) {
                last = new Failed(e.code(), e.getMessage());
            } catch (StackOverflowError e) {
                last = new Failed(ErrorCode.CONVERSION_FAILED,
                        "A estrutura do arquivo é complexa demais para ser convertida.");
            } catch (RuntimeException | LinkageError e) {
                last = new Failed(ErrorCode.INTERNAL_ERROR, "Erro interno durante a conversão.");
            }
            answered = true;
            WorkerProtocol.write(out, last);
            return 0;
        } catch (IOException | RuntimeException e) {
            return ABANDONED;
        }
    }

    private static List<ProducedOutput> run(List<ConversionProvider> providers, Request request,
            DataOutputStream out) throws MorphException {
        ProviderRegistry registry = new ProviderRegistry(providers);
        ConversionProvider provider = registry.providers().stream()
                .filter(p -> p.descriptor().id().equals(request.providerId())).findFirst()
                .orElseThrow(() -> unavailable());
        Capability capability = provider.capabilities().stream()
                .filter(c -> c.source().equals(request.source()) && c.target().equals(request.target()))
                .findFirst().orElseThrow(() -> unavailable());
        List<SourceFile> sources = new ArrayList<>();
        for (WorkerProtocol.Input input : request.inputs()) {
            sources.add(new SourceFile(input.path(), registry.formats().require(input.format()), input.size()));
        }
        ResolvedOptions options = ResolvedOptions.resolve(capability.options(),
                new ConversionOptions(request.options()));
        Context context = new Context(capability, sources, registry.formats().require(request.target()), options,
                request.limits(), request.workDirectory(), out);

        List<ProducedOutput> outputs = ConversionPipeline.convert(provider, context);
        for (ProducedOutput output : outputs) {
            // Only names travel back; anything elsewhere could not be named, so it is refused here.
            if (!request.workDirectory().equals(output.file().toAbsolutePath().normalize().getParent())) {
                throw ConversionPipeline.rejected("arquivo fora da área temporária", null);
            }
            ConversionPipeline.check(output);
        }
        return outputs;
    }

    private static MorphException unavailable() {
        return new MorphException(ErrorCode.PROVIDER_UNAVAILABLE,
                "O conversor escolhido não está disponível no processo de conversão.");
    }

    /** Without this, a child whose engine was killed would keep converting for nobody until its own end. */
    private static void endWithTheEngine(InputStream fromEngine) {
        Thread watcher = new Thread(() -> {
            try {
                while (fromEngine.read() != -1) {
                    // Nothing else is ever sent; keep waiting for the end.
                }
            } catch (IOException e) {
                // Same as the end of the stream.
            }
            if (!answered) {
                Runtime.getRuntime().halt(ABANDONED);
            }
        }, "morph-engine-watcher");
        watcher.setDaemon(true);
        watcher.start();
    }

    /** The provider's view of the conversion, the same as in the engine's process. */
    private static final class Context implements ConversionContext {
        private static final CancellationToken NEVER = new CancellationToken() {
            @Override
            public boolean isCancelled() {
                return false; // the engine cancels by ending the whole process
            }

            @Override
            public void throwIfCancelled() {
            }

            @Override
            public Registration onCancel(Runnable action) {
                return () -> { };
            }
        };

        private final Capability capability;
        private final List<SourceFile> inputs;
        private final FormatDescriptor target;
        private final ResolvedOptions options;
        private final ResourceLimits limits;
        private final Path workDirectory;
        private final DataOutputStream out;
        private final AtomicInteger outputs = new AtomicInteger();
        private double reported;

        Context(Capability capability, List<SourceFile> inputs, FormatDescriptor target, ResolvedOptions options,
                ResourceLimits limits, Path workDirectory, DataOutputStream out) {
            this.capability = capability;
            this.inputs = List.copyOf(inputs);
            this.target = target;
            this.options = options;
            this.limits = limits;
            this.workDirectory = workDirectory;
            this.out = out;
        }

        @Override
        public Capability capability() {
            return capability;
        }

        @Override
        public List<SourceFile> inputs() {
            return inputs;
        }

        @Override
        public FormatDescriptor target() {
            return target;
        }

        @Override
        public ResolvedOptions options() {
            return options;
        }

        @Override
        public ResourceLimits limits() {
            return limits;
        }

        @Override
        public CancellationToken cancellation() {
            return NEVER;
        }

        @Override
        public Path workDirectory() {
            return workDirectory;
        }

        @Override
        public Path newOutputFile() {
            return workDirectory.resolve("output-%d.%s".formatted(outputs.incrementAndGet(),
                    target.canonicalExtension()));
        }

        /** Only visible changes cross the process boundary. */
        @Override
        public synchronized void progress(double fraction) {
            double value = Math.clamp(fraction, 0.0, 1.0);
            if (value - reported >= 0.01 || (value == 1.0 && reported < 1.0)) {
                reported = value;
                send(new Progress(value));
            }
        }

        @Override
        public void warn(String message) {
            send(new Warning(message));
        }

        private void send(Answer answer) {
            try {
                WorkerProtocol.write(out, answer);
            } catch (IOException e) {
                Runtime.getRuntime().halt(ABANDONED);
            }
        }
    }
}
