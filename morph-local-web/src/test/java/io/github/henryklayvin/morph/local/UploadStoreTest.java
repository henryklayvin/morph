package io.github.henryklayvin.morph.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UploadStoreTest {

    @TempDir
    Path temp;

    @Test
    void refusedUploadsDoNotLoosenTheCeiling() throws Exception {
        UploadStore store = new UploadStore(temp, 100, 1000);
        for (int i = 0; i < 5; i++) {
            store.receive("s", "ok", bytes(100));
        }
        for (int i = 0; i < 20; i++) {
            assertThrows(ApiException.class, () -> store.receive("s", "big", bytes(150)));
        }
        for (int i = 0; i < 5; i++) {
            store.receive("s", "ok", bytes(100));
        }
        assertEquals(413,
                assertThrows(ApiException.class, () -> store.receive("s", "one too many", bytes(1))).status());
        assertEquals(10, count());
    }

    @Test
    void interruptedUploadsAreErasedAndReleased() throws Exception {
        UploadStore store = new UploadStore(temp, 100, 100);
        for (int i = 0; i < 5; i++) {
            assertThrows(IOException.class, () -> store.receive("s", "cut", new InputStream() {
                private int sent;

                @Override
                public int read() throws IOException {
                    if (sent++ >= 80) {
                        throw new IOException("connection reset");
                    }
                    return 1;
                }
            }));
        }
        assertEquals(0, count());
        store.receive("s", "ok", bytes(100));
    }

    @Test
    void removalAndIdleTimeFreeSpace() throws Exception {
        UploadStore store = new UploadStore(temp, 100, 100);
        store.remove("s", store.receive("s", "a", bytes(100)).id());
        store.receive("s", "b", bytes(100));
        store.removeIdle(Duration.ofSeconds(-1));
        assertEquals(0, count());
        store.receive("s", "c", bytes(100));
    }

    /** Windows refuses to delete a file that a conversion still reads; a non-empty directory fails the same way. */
    @Test
    void spaceIsReturnedOnlyWhenTheBytesAreReallyGone() throws Exception {
        UploadStore store = new UploadStore(temp, 100, 100);
        UploadStore.Upload held = store.receive("s", "held", bytes(100));
        Path path = held.asInput().path();
        Files.delete(path);
        Files.writeString(Files.createDirectory(path).resolve("in-use"), "x");

        store.remove("s", held.id());
        assertEquals(404, assertThrows(ApiException.class, () -> store.require("s", held.id())).status());
        assertEquals(413, assertThrows(ApiException.class, () -> store.receive("s", "next", bytes(1))).status());

        Files.delete(path.resolve("in-use"));
        store.removeIdle(Duration.ofHours(1)); // the periodic clean-up retries
        assertEquals(0, count());
        store.receive("s", "next", bytes(100));
    }

    @Test
    void filesExistOnlyForTheSessionThatSentThem() throws Exception {
        UploadStore store = new UploadStore(temp, 100, 1000);
        UploadStore.Upload mine = store.receive("mine", "a", bytes(10));
        assertEquals(404, assertThrows(ApiException.class, () -> store.require("other", mine.id())).status());
        store.remove("other", mine.id());
        assertEquals(mine, store.require("mine", mine.id()));
        assertEquals(1, count());
    }

    private static InputStream bytes(int count) {
        return new ByteArrayInputStream(new byte[count]);
    }

    private long count() throws IOException {
        try (var list = Files.list(temp)) {
            return list.count();
        }
    }
}
