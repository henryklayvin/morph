package io.github.henryklayvin.morph.engine;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Starts the conversion processes without network, where the operating system allows it without administrator
 * rights (docs/adr/0016). The command in {@code prefix} replaces itself with the child, so the process the engine
 * watches and kills is the child itself.
 *
 * @param blocks      whether the operating system really keeps the child off the network
 * @param description what is in place, for people ({@code morph doctor})
 * @param prefix      command placed before {@code java}
 */
public record NetworkSandbox(boolean blocks, String description, List<String> prefix) {

    /** Everything the child needs is local: files, and pipes to the engine. */
    static final String MAC_PROFILE = "(version 1)(allow default)(deny network*)";

    private static volatile NetworkSandbox detected;

    public NetworkSandbox {
        Objects.requireNonNull(description, "description");
        prefix = List.copyOf(prefix);
    }

    public static NetworkSandbox none(String why) {
        return new NetworkSandbox(false, why, List.of());
    }

    /** What this machine offers, tried once per process. */
    public static NetworkSandbox detect() {
        NetworkSandbox known = detected;
        if (known == null) {
            known = probe(System.getProperty("os.name").toLowerCase(Locale.ROOT));
            detected = known;
        }
        return known;
    }

    private static NetworkSandbox probe(String os) {
        if (os.startsWith("linux")) {
            // A user namespace lets an ordinary account own a network namespace, which starts with no interface but
            // a loopback that is down. --map-current-user (util-linux 2.38) keeps the account's own id inside.
            for (String mapping : List.of("--map-current-user", "--map-root-user")) {
                List<String> prefix = List.of("unshare", "--user", mapping, "--net", "--");
                if (works(prefix)) {
                    return new NetworkSandbox(true, "espaço de rede próprio e vazio (unshare)", prefix);
                }
            }
            return none("este Linux não permite namespaces sem privilégio (docs/adr/0016-processos-sem-rede.md)");
        }
        if (os.startsWith("mac")) {
            List<String> prefix = List.of("/usr/bin/sandbox-exec", "-p", MAC_PROFILE);
            if (Files.isExecutable(Path.of(prefix.getFirst())) && works(prefix)) {
                return new NetworkSandbox(true, "sandbox do macOS que nega toda rede (sandbox-exec)", prefix);
            }
            return none("o sandbox do macOS não está disponível");
        }
        if (os.startsWith("windows")) {
            return none("o Windows não oferece um bloqueio de rede sem permissão de administrador");
        }
        return none("este sistema não oferece um bloqueio de rede conhecido pelo Morph");
    }

    /** Runs a harmless program under the prefix: refusals show up here, not in the middle of a conversion. */
    private static boolean works(List<String> prefix) {
        List<String> command = new ArrayList<>(prefix);
        command.add("true");
        try {
            Process process = new ProcessBuilder(command).redirectOutput(Redirect.DISCARD)
                    .redirectError(Redirect.DISCARD).start();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
