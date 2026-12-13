package io.github.henryklayvin.morph.engine;

import io.github.henryklayvin.morph.contracts.ErrorCode;
import io.github.henryklayvin.morph.contracts.FormatId;
import io.github.henryklayvin.morph.contracts.ResourceLimits;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the engine and a child process tell each other. The request travels on the child's standard input, which
 * stays open so that the child notices when the engine dies. The answers are framed binary messages appended to
 * {@value #ANSWERS} in the work directory: not the standard output, which the JVM itself writes to when it sees fit
 * (logging, warnings, the flight recorder).
 *
 * <p>The engine treats every answer as untrusted: the child has just parsed a file that may be hostile, and code
 * running in it may no longer be Morph's. Sizes are bounded, unknown frames end the conversion, and nothing the child
 * says can make the engine read or deliver a file outside the work directory.
 */
final class WorkerProtocol {

    /** "MRPH": starts the request and every answer, so that stray bytes on the output are recognised as such. */
    static final int MAGIC = 0x4D525048;
    static final String ANSWERS = ".morph-answers";
    static final int VERSION = 1;
    static final int MAX_OUTPUTS = 10_000;
    static final int MAX_WARNINGS = 64;
    static final int MAX_PROPERTIES = 32;
    static final int MAX_TEXT = 500;

    private WorkerProtocol() {
    }

    record Input(Path path, FormatId format, long size) {
    }

    record Request(String providerId, FormatId source, FormatId target, List<Input> inputs,
            Map<String, String> options, ResourceLimits limits, Path workDirectory) {
    }

    sealed interface Answer {
    }

    record Progress(double fraction) implements Answer {
    }

    record Warning(String message) implements Answer {
    }

    /** @param name a plain file name inside the work directory */
    record Output(String name, Map<String, String> properties) implements Answer {
    }

    record Done() implements Answer {
    }

    record Failed(ErrorCode code, String message) implements Answer {
    }

    /** The child broke the protocol: garbage, a wrong frame or a value out of bounds. */
    static final class Violation extends IOException {
        Violation(String message) {
            super(message);
        }
    }

    private static final byte PROGRESS = 'P';
    private static final byte WARNING = 'W';
    private static final byte OUTPUT = 'O';
    private static final byte DONE = 'D';
    private static final byte FAILED = 'F';

    static void write(DataOutputStream out, Request request) throws IOException {
        out.writeInt(MAGIC);
        out.writeInt(VERSION);
        out.writeUTF(request.providerId());
        out.writeUTF(request.source().value());
        out.writeUTF(request.target().value());
        out.writeInt(request.inputs().size());
        for (Input input : request.inputs()) {
            out.writeUTF(input.path().toString());
            out.writeUTF(input.format().value());
            out.writeLong(input.size());
        }
        out.writeInt(request.options().size());
        for (Map.Entry<String, String> option : request.options().entrySet()) {
            out.writeUTF(option.getKey());
            out.writeUTF(option.getValue());
        }
        ResourceLimits limits = request.limits();
        out.writeLong(limits.maxInputBytes());
        out.writeLong(limits.maxOutputBytes());
        out.writeLong(limits.maxPixels());
        out.writeLong(limits.maxWorkingMemoryBytes());
        out.writeInt(limits.maxPages());
        out.writeLong(limits.timeout().toMillis());
        out.writeUTF(request.workDirectory().toString());
        out.flush();
    }

    /** Read by the child, from the engine that started it. */
    static Request readRequest(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC || in.readInt() != VERSION) {
            throw new Violation("Not a Morph request");
        }
        String provider = in.readUTF();
        FormatId source = FormatId.of(in.readUTF());
        FormatId target = FormatId.of(in.readUTF());
        List<Input> inputs = new ArrayList<>();
        for (int i = in.readInt(); i > 0; i--) {
            inputs.add(new Input(Path.of(in.readUTF()), FormatId.of(in.readUTF()), in.readLong()));
        }
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = in.readInt(); i > 0; i--) {
            options.put(in.readUTF(), in.readUTF());
        }
        ResourceLimits limits = new ResourceLimits(in.readLong(), in.readLong(), in.readLong(), in.readLong(),
                in.readInt(), Duration.ofMillis(in.readLong()));
        return new Request(provider, source, target, inputs, options, limits, Path.of(in.readUTF()));
    }

    static void write(DataOutputStream out, Answer answer) throws IOException {
        synchronized (out) {
            out.writeInt(MAGIC);
            switch (answer) {
                case Progress p -> {
                    out.writeByte(PROGRESS);
                    out.writeDouble(p.fraction());
                }
                case Warning w -> {
                    out.writeByte(WARNING);
                    out.writeUTF(bounded(w.message()));
                }
                case Output o -> {
                    out.writeByte(OUTPUT);
                    out.writeUTF(o.name());
                    out.writeInt(o.properties().size());
                    for (Map.Entry<String, String> property : o.properties().entrySet()) {
                        out.writeUTF(bounded(property.getKey()));
                        out.writeUTF(bounded(property.getValue()));
                    }
                }
                case Done d -> out.writeByte(DONE);
                case Failed f -> {
                    out.writeByte(FAILED);
                    out.writeUTF(f.code().name());
                    out.writeUTF(bounded(f.message()));
                }
            }
            out.flush();
        }
    }

    /** Read by the engine, from a child it does not trust. */
    static Answer readAnswer(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC) {
            throw new Violation("Unexpected bytes on the output of the child");
        }
        byte type = in.readByte();
        return switch (type) {
            case PROGRESS -> {
                double fraction = in.readDouble();
                if (!(fraction >= 0 && fraction <= 1)) {
                    throw new Violation("Progress out of range");
                }
                yield new Progress(fraction);
            }
            case WARNING -> new Warning(text(in.readUTF()));
            case OUTPUT -> {
                String name = in.readUTF();
                int count = in.readInt();
                if (count < 0 || count > MAX_PROPERTIES) {
                    throw new Violation("Too many properties");
                }
                Map<String, String> properties = new LinkedHashMap<>();
                for (int i = 0; i < count; i++) {
                    properties.put(text(in.readUTF()), text(in.readUTF()));
                }
                yield new Output(name, properties);
            }
            case DONE -> new Done();
            case FAILED -> {
                String code = in.readUTF();
                ErrorCode known;
                try {
                    known = ErrorCode.valueOf(code);
                } catch (IllegalArgumentException e) {
                    throw new Violation("Unknown error code");
                }
                yield new Failed(known, text(in.readUTF()));
            }
            default -> throw new Violation("Unknown message type");
        };
    }

    /** Text the user may read: no control characters, bounded length. */
    static String text(String raw) {
        String clean = raw.replaceAll("\\p{Cntrl}", " ").strip();
        return clean.length() > MAX_TEXT ? clean.substring(0, MAX_TEXT) : clean;
    }

    private static String bounded(String raw) {
        return raw.length() > MAX_TEXT ? raw.substring(0, MAX_TEXT) : raw;
    }
}
