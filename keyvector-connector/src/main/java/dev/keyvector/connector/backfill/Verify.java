package dev.keyvector.connector.backfill;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.keyvector.connector.SyncEngine;
import dev.keyvector.connector.embed.Embedder;
import dev.keyvector.connector.model.Action;
import dev.keyvector.connector.model.Change;
import dev.keyvector.connector.model.Chunker;
import dev.keyvector.connector.model.Planner;
import dev.keyvector.connector.model.RowKey;
import dev.keyvector.connector.sink.Documents;
import dev.keyvector.connector.sink.Hashes;
import dev.keyvector.connector.sink.RowHashes;
import dev.keyvector.connector.sink.VectorSink;

/**
 * Checks the index against the table, in both directions, and reports what does not match.
 *
 * <p><b>Table to index:</b> each sampled row is planned exactly as a backfill would plan it,
 * and its vector is looked up. A row that should have a vector and has none is
 * <i>missing</i>; one whose stored metadata (or chunk count, or stored text) differs from
 * what the row would produce now is <i>stale</i>; one that should have no vector (its text
 * renders empty and {@code on-empty-text} is delete) but has one is <i>orphaned</i>.
 *
 * <p><b>Index to table:</b> each sampled vector key is traced back to its row. A key whose
 * row is gone, or whose row would not be indexed, is <i>orphaned</i>. A key that is the wrong
 * shape for the current settings (a chunk with chunking off, a bare key with it on, or a
 * chunk numbered past the row's chunk count) is a <i>stray</i>: a leftover the next change to
 * that row may not clean up. A key that is not a Keyvector row key at all is
 * <i>unreadable</i>, and is reported but never touched.
 *
 * <p>The text itself is compared only when the index stores it ({@code sync.store-text-as})
 * or when {@code compareVectors} re-embeds the sampled rows: a vector cannot be read back
 * into words. Without either, a row whose text changed but whose metadata did not looks the
 * same as a correct one, and the report says so. A sink that {@linkplain VectorSink#keepsHashes()
 * keeps hashes} (Cassandra) is the exception: the text's hash is compared, at no embedding cost.
 *
 * <p>Read-only unless {@link #fix} is called. Fixing goes through {@link Resync}, which reads
 * each row's current state, so it is safe while the stream is running.
 */
public final class Verify {

    private static final Logger logger = LoggerFactory.getLogger(Verify.class);

    /** Below this cosine similarity a re-embedded text counts as different from the stored one. */
    static final double SAME_TEXT = 0.999;
    static final int BATCH = 100;

    private final TableRows rows;
    private final Planner planner;
    private final Chunker chunker;
    private final VectorSink sink;
    private final Embedder embedder;

    /**
     * @param chunker  null when chunking is off
     * @param embedder null unless the stored vectors are to be compared
     */
    public Verify(TableRows rows, Planner planner, Chunker chunker, VectorSink sink, Embedder embedder) {
        this.rows = rows;
        this.planner = planner;
        this.chunker = chunker;
        this.sink = sink;
        this.embedder = embedder;
    }

    /** @param rowSample rows to check, 0 for every row; @param keySample vector keys, 0 for all */
    public record Options(long rowSample, long keySample, int pageSize, boolean compareVectors) {
    }

    /** What did not match, by row key (and by vector key for strays). */
    public static final class Report {
        public long rowsChecked;
        public long keysChecked;
        public long rowsSkipped;
        public final Set<String> missing = new LinkedHashSet<>();
        public final Set<String> stale = new LinkedHashSet<>();
        public final Set<String> orphaned = new LinkedHashSet<>();
        public final Set<String> strays = new LinkedHashSet<>();
        public final Set<String> unreadable = new LinkedHashSet<>();
        public boolean textCompared;

        public boolean clean() {
            return missing.isEmpty() && stale.isEmpty() && orphaned.isEmpty() && strays.isEmpty();
        }
    }

    public Report run(Options o) throws Exception {
        Report report = new Report();
        report.textCompared = o.compareVectors() || planner.metadata().textKey() != null || sink.keepsHashes();
        checkRows(o, report);
        checkKeys(o, report);
        logger.info("Verify: {} rows and {} vector keys checked; {} missing, {} stale, {} orphaned, {} strays, {} unreadable",
            report.rowsChecked, report.keysChecked, report.missing.size(), report.stale.size(),
            report.orphaned.size(), report.strays.size(), report.unreadable.size());
        return report;
    }

    // ---- table to index -------------------------------------------------------------------

    private void checkRows(Options o, Report report) throws Exception {
        List<Map<String, Object>> batch = new ArrayList<>(BATCH);
        Exception[] failure = {null};
        rows.scan(o.pageSize(), row -> {
            batch.add(row);
            report.rowsChecked++;
            if (batch.size() >= BATCH) {
                try {
                    checkRowBatch(batch, o.compareVectors(), report);
                } catch (Exception e) {
                    failure[0] = e;
                    return false;
                }
                batch.clear();
            }
            return o.rowSample() <= 0 || report.rowsChecked < o.rowSample();
        });
        if (failure[0] != null) {
            throw failure[0];
        }
        checkRowBatch(batch, o.compareVectors(), report);
    }

    /** What the index should hold for one row. */
    private record Expected(String row, String indexKey, Action action, List<String> chunks) {
        boolean indexed() {
            return action != null && action.kind() == Action.Kind.UPSERT;
        }

        /** The text of the vector stored under {@link #indexKey}. */
        String firstText() {
            return chunks == null ? action.text() : chunks.get(0);
        }
    }

    private void checkRowBatch(List<Map<String, Object>> batch, boolean compareVectors, Report report) throws Exception {
        if (batch.isEmpty()) {
            return;
        }
        List<Expected> expected = new ArrayList<>(batch.size());
        for (Map<String, Object> row : batch) {
            Expected e = expect(row);
            if (e == null) {
                report.rowsSkipped++;
            } else {
                expected.add(e);
            }
        }
        List<String> keys = new ArrayList<>(expected.size());
        expected.forEach(e -> keys.add(e.indexKey()));
        Map<String, Map<String, Object>> stored = sink.metadata(keys);

        List<Expected> present = new ArrayList<>();
        for (Expected e : expected) {
            Map<String, Object> meta = stored.get(e.indexKey());
            if (!e.indexed()) {
                if (meta != null) {
                    report.orphaned.add(e.row());
                }
            } else if (meta == null) {
                report.missing.add(e.row());
            } else if (!normalize(expectedMetadata(e)).equals(normalize(meta))) {
                report.stale.add(e.row());
            } else {
                present.add(e);
            }
        }
        if (sink.keepsHashes() && !present.isEmpty()) {
            present = compareHashes(present, report);
        }
        if (compareVectors && embedder != null && !present.isEmpty()) {
            compareVectors(present, report);
        }
    }

    /**
     * Plans the row as a backfill would. Null when there is nothing to check: the key cannot be
     * stored, or the text is empty and {@code on-empty-text} leaves whatever is there.
     */
    private Expected expect(Map<String, Object> row) {
        Planner.Plan plan = planner.plan(List.of(new Change(rows.keyOf(row), null, row, null)));
        if (plan.actions().isEmpty()) {
            return null;
        }
        Action a = plan.actions().get(0);
        String indexKey = chunker == null ? a.key() : RowKey.chunkKey(a.key(), 0);
        List<String> chunks = chunker != null && a.kind() == Action.Kind.UPSERT ? chunker.split(a.text()) : null;
        return new Expected(a.key(), indexKey, a, chunks);
    }

    /** The metadata the sync would store under the row's index key, chunk fields included. */
    private Map<String, Object> expectedMetadata(Expected e) {
        Map<String, Object> meta = new LinkedHashMap<>(e.action().metadata());
        if (e.chunks() != null) {
            String textKey = planner.metadata().textKey();
            if (textKey != null && meta.containsKey(textKey)) {
                meta.put(textKey, e.chunks().get(0));
            }
            meta.put(SyncEngine.CHUNK, 0);
            meta.put(SyncEngine.CHUNKS, e.chunks().size());
        }
        return meta;
    }

    /** Through the same conversion stored metadata went through, so 3.0 and 3 compare equal. */
    static Map<String, Object> normalize(Map<String, Object> meta) {
        return Documents.toMap(Documents.of(meta));
    }

    /** Marks stale every row whose text no longer hashes to what was embedded; returns the rest. */
    private List<Expected> compareHashes(List<Expected> present, Report report) throws Exception {
        List<String> keys = new ArrayList<>(present.size());
        present.forEach(e -> keys.add(e.indexKey()));
        Map<String, Hashes> stored = sink.hashes(keys);
        List<Expected> same = new ArrayList<>(present.size());
        for (Expected e : present) {
            Hashes was = stored.get(e.indexKey());
            String now = RowHashes.of(e.action().text(), e.action().metadata(), chunker == null ? null : chunker.signature()).text();
            if (was != null && !now.equals(was.text())) {
                report.stale.add(e.row());
            } else {
                same.add(e);
            }
        }
        return same;
    }

    private void compareVectors(List<Expected> present, Report report) throws Exception {
        List<String> texts = new ArrayList<>(present.size());
        List<String> keys = new ArrayList<>(present.size());
        for (Expected e : present) {
            texts.add(e.firstText());
            keys.add(e.indexKey());
        }
        List<float[]> fresh = embedder.embedDocuments(texts);
        Map<String, float[]> stored = sink.vectors(keys);
        for (int i = 0; i < present.size(); i++) {
            float[] old = stored.get(keys.get(i));
            if (old == null || cosine(old, fresh.get(i)) < SAME_TEXT) {
                report.stale.add(present.get(i).row());
            }
        }
    }

    static double cosine(float[] a, float[] b) {
        if (a.length != b.length) {
            return -1;
        }
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return na == 0 || nb == 0 ? (na == nb ? 1 : 0) : dot / Math.sqrt(na * nb);
    }

    // ---- index to table -------------------------------------------------------------------

    private void checkKeys(Options o, Report report) throws Exception {
        List<String> keys = new ArrayList<>();
        sink.listKeys(k -> {
            keys.add(k);
            return o.keySample() <= 0 || keys.size() < o.keySample();
        });
        report.keysChecked = keys.size();

        // One read per row, however many of its chunks were listed.
        Map<String, List<String>> byRow = new LinkedHashMap<>();
        for (String k : keys) {
            byRow.computeIfAbsent(RowKey.rowOf(k), r -> new ArrayList<>()).add(k);
        }
        Map<String, Expected> cache = new HashMap<>();
        for (Map.Entry<String, List<String>> entry : byRow.entrySet()) {
            String row = entry.getKey();
            Map<String, String> decoded;
            try {
                decoded = RowKey.decode(row);
            } catch (IllegalArgumentException e) {
                report.unreadable.addAll(entry.getValue());
                continue;
            }
            Map<String, Object> current;
            try {
                current = rows.fetch(decoded);
            } catch (IllegalArgumentException e) {
                // The key names columns this table does not have, or a value its type cannot hold.
                report.unreadable.addAll(entry.getValue());
                continue;
            }
            if (current == null) {
                report.orphaned.add(row);
                continue;
            }
            Expected e = cache.computeIfAbsent(row, r -> expect(current));
            if (e == null) {
                continue; // empty text left alone, or an unstorable key: nothing to say
            }
            if (!e.indexed()) {
                report.orphaned.add(row);
                continue;
            }
            for (String k : entry.getValue()) {
                int n = RowKey.chunkOf(k);
                boolean stray = chunker == null ? n >= 0 : (n < 0 || n >= e.chunks().size());
                if (stray) {
                    report.strays.add(k);
                }
            }
        }
    }

    // ---- fix ------------------------------------------------------------------------------

    /** What {@link #fix} did. */
    public record Fixed(SyncEngine.Result resynced, int straysDeleted) {
    }

    /**
     * Resyncs every row reported missing, stale or orphaned, and every row with a stray key,
     * then deletes the strays: after the resync each row's chunk count is current, so a stray
     * is a key nothing will ever clean up.
     * Unreadable keys are left alone, since nothing says they are Keyvector's to delete.
     */
    public Fixed fix(Report report, Resync resync) throws Exception {
        Set<String> rowsToResync = new LinkedHashSet<>();
        rowsToResync.addAll(report.missing);
        rowsToResync.addAll(report.stale);
        rowsToResync.addAll(report.orphaned);
        // A row with a stray chunk may also hold a stale chunk count: resync it so the count is current.
        report.strays.forEach(k -> rowsToResync.add(RowKey.rowOf(k)));
        SyncEngine.Result r = SyncEngine.Result.empty();
        List<String> all = new ArrayList<>(rowsToResync);
        for (int i = 0; i < all.size(); i += BATCH) {
            r = r.plus(resync.keys(all.subList(i, Math.min(all.size(), i + BATCH))));
        }
        if (!report.strays.isEmpty()) {
            sink.delete(new ArrayList<>(report.strays));
        }
        return new Fixed(r, report.strays.size());
    }
}
