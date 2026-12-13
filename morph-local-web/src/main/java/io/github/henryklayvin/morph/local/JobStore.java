package io.github.henryklayvin.morph.local;

import io.github.henryklayvin.morph.engine.ConversionJob;
import io.github.henryklayvin.morph.engine.Workspaces;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Conversions requested through the browser and the directories holding their results. Like uploads, each one
 * belongs to the session that asked for it.
 */
final class JobStore {

    static final class Entry {
        private final String owner;
        private final ConversionJob job;
        private final Path directory;
        private volatile Instant lastUse = Instant.now();

        private Entry(String owner, ConversionJob job, Path directory) {
            this.owner = owner;
            this.job = job;
            this.directory = directory;
        }

        ConversionJob job() {
            return job;
        }
    }

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    void add(String owner, ConversionJob job, Path directory) {
        entries.put(job.id(), new Entry(owner, job, directory));
    }

    Entry require(String owner, String id) {
        Entry entry = entries.get(id);
        if (entry == null || !entry.owner.equals(owner)) {
            throw ApiException.notFound();
        }
        entry.lastUse = Instant.now();
        return entry;
    }

    /** Idempotent, and silent about conversions of other sessions: they are neither removed nor revealed. */
    void remove(String owner, String id) {
        Entry entry = entries.get(id);
        if (entry != null && entry.owner.equals(owner)) {
            erase(entry);
        }
    }

    void removeIdle(Duration limit) {
        Instant threshold = Instant.now().minus(limit);
        entries.values().stream().filter(e -> e.lastUse.isBefore(threshold)).toList().forEach(this::erase);
    }

    private void erase(Entry entry) {
        if (entries.remove(entry.job.id(), entry)) {
            entry.job.cancel();
            Workspaces.deleteTree(entry.directory);
        }
    }
}
