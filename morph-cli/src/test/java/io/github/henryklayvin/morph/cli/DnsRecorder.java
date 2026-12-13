package io.github.henryklayvin.morph.cli;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

/**
 * Replaces the JVM's name resolution during the tests (registered through META-INF/services). Contacting any remote
 * service starts with a lookup, so recording and refusing them makes an accidental "phone home" visible.
 *
 * <p>Child processes that run conversions load it too; they write their lookups to the file named by
 * {@value #LOG_PROPERTY}, since their memory is out of reach.
 */
public final class DnsRecorder extends InetAddressResolverProvider {

    static final List<String> LOOKUPS = new CopyOnWriteArrayList<>();
    static final String LOG_PROPERTY = "morph.test.dnslog";

    @Override
    public InetAddressResolver get(Configuration configuration) {
        InetAddressResolver system = configuration.builtinResolver();
        return new InetAddressResolver() {
            @Override
            public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
                if (host.equals("localhost")) {
                    return system.lookupByName(host, policy);
                }
                record(host);
                throw new UnknownHostException("Refused by the test resolver");
            }

            @Override
            public String lookupByAddress(byte[] address) throws UnknownHostException {
                if (InetAddress.getByAddress(address).isLoopbackAddress()) {
                    return "localhost";
                }
                record(InetAddress.getByAddress(address).getHostAddress());
                throw new UnknownHostException("Refused by the test resolver");
            }
        };
    }

    private static void record(String name) {
        LOOKUPS.add(name);
        String log = System.getProperty(LOG_PROPERTY);
        if (log != null) {
            try {
                Files.writeString(Path.of(log), name + System.lineSeparator(), StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Override
    public String name() {
        return "morph-test-dns-recorder";
    }
}
