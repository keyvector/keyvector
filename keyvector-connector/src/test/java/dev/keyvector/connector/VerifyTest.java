package dev.keyvector.connector;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;

import dev.keyvector.connector.backfill.Resync;
import dev.keyvector.connector.backfill.TableRows;
import dev.keyvector.connector.backfill.Verify;
import dev.keyvector.connector.model.Change;
import dev.keyvector.connector.model.Chunker;
import dev.keyvector.connector.model.MetadataMapper;
import dev.keyvector.connector.model.Planner;
import dev.keyvector.connector.model.TextTemplate;
import dev.keyvector.connector.sink.VectorDoc;

class VerifyTest {

    /** A table keyed by one bigint column, {@code id}. */
    static final class FakeTable implements TableRows {
        final TreeMap<Long, Map<String, Object>> rows = new TreeMap<>();

        void put(long id, String body, String tag) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("body", body);
            m.put("tag", tag);
            rows.put(id, m);
        }

        @Override
        public long scan(int pageSize, Predicate<Map<String, Object>> consumer) {
            long n = 0;
            for (Map<String, Object> r : new ArrayList<>(rows.values())) {
                n++;
                if (!consumer.test(r)) {
                    break;
                }
            }
            return n;
        }

        @Override
        public Map<String, Object> fetch(Map<String, String> key) {
            String id = key.get("id");
            if (id == null) {
                throw new IllegalArgumentException("no id");
            }
            return rows.get(Long.parseLong(id));
        }

        @Override
        public Map<String, Object> keyOf(Map<String, Object> row) {
            return Map.of("id", row.get("id"));
        }
    }

    private final SyncEngineTest.FakeEmbedder embedder = new SyncEngineTest.FakeEmbedder();
    private final SyncEngineTest.FakeSink sink = new SyncEngineTest.FakeSink();
    private final FakeTable table = new FakeTable();

    private static Planner planner(String textKey, int reserve) {
        return new Planner(TextTemplate.of(List.of("body"), null, 100_000), new MetadataMapper(List.of("tag"), textKey),
            Planner.EmptyText.DELETE, reserve);
    }

    /** Plain: one vector per row, no stored text. */
    private final Planner plain = planner(null, 0);
    private final SyncEngine plainEngine = new SyncEngine(plain, embedder, sink);

    private final Chunker chunker = new Chunker(10, 0, 100);
    private final Planner chunkedPlanner = planner("text", chunker.keySuffixLength());
    private final SyncEngine chunkedEngine = new SyncEngine(chunkedPlanner, embedder, sink, chunker);

    private static final Verify.Options ALL = new Verify.Options(0, 0, 100, false);

    private void syncAll(SyncEngine engine) throws Exception {
        List<Change> changes = new ArrayList<>();
        table.rows.values().forEach(r -> changes.add(new Change(table.keyOf(r), null, r, null)));
        engine.apply(changes);
    }

    private Verify plainVerify(boolean vectors) {
        return new Verify(table, plain, null, sink, vectors ? embedder : null);
    }

    private Verify chunkedVerify() {
        return new Verify(table, chunkedPlanner, chunker, sink, null);
    }

    private static String words(int n) {
        List<String> w = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            w.add("w" + i);
        }
        return String.join(" ", w);
    }

    @Test
    void aSyncedIndexIsClean() throws Exception {
        table.put(1, "hello", "a");
        table.put(2, "bye", "b");
        syncAll(plainEngine);
        Verify.Report r = plainVerify(false).run(ALL);
        assertTrue(r.clean());
        assertEquals(2, r.rowsChecked);
        assertEquals(2, r.keysChecked);
        assertFalse(r.textCompared, "with no stored text and no re-embedding, the text was not compared");
    }

    @Test
    void aRowWithNoVectorIsMissingAndFixEmbedsIt() throws Exception {
        table.put(1, "hello", "a");
        syncAll(plainEngine);
        table.put(2, "never synced", "a");
        Verify v = plainVerify(false);
        Verify.Report r = v.run(ALL);
        assertEquals(List.of("id=2"), new ArrayList<>(r.missing));
        assertFalse(r.clean());

        v.fix(r, new Resync(table, plainEngine));
        assertTrue(sink.index.containsKey("id=2"));
        assertTrue(v.run(ALL).clean());
    }

    @Test
    void changedMetadataIsStale() throws Exception {
        table.put(1, "hello", "a");
        syncAll(plainEngine);
        table.put(1, "hello", "b");
        Verify.Report r = plainVerify(false).run(ALL);
        assertEquals(List.of("id=1"), new ArrayList<>(r.stale));
    }

    @Test
    void changedTextIsInvisibleWithoutStoredTextButReEmbeddingFindsIt() throws Exception {
        table.put(1, "hello", "a");
        syncAll(plainEngine);
        table.put(1, "a much longer text than before", "a");
        assertTrue(plainVerify(false).run(ALL).clean(), "metadata alone cannot see a text change");

        Verify.Report r = plainVerify(true).run(new Verify.Options(0, 0, 100, true));
        assertTrue(r.textCompared);
        assertEquals(List.of("id=1"), new ArrayList<>(r.stale));
    }

    @Test
    void reEmbeddingAnUnchangedRowIsNotStale() throws Exception {
        table.put(1, "hello", "a");
        syncAll(plainEngine);
        assertTrue(plainVerify(true).run(new Verify.Options(0, 0, 100, true)).clean());
    }

    @Test
    void aVectorWhoseRowIsGoneIsOrphanedAndFixDeletesIt() throws Exception {
        table.put(1, "hello", "a");
        table.put(2, "bye", "a");
        syncAll(plainEngine);
        table.rows.remove(2L);
        Verify v = plainVerify(false);
        Verify.Report r = v.run(ALL);
        assertEquals(List.of("id=2"), new ArrayList<>(r.orphaned));

        v.fix(r, new Resync(table, plainEngine));
        assertFalse(sink.index.containsKey("id=2"));
        assertTrue(v.run(ALL).clean());
    }

    @Test
    void aVectorForARowWhoseTextIsNowEmptyIsOrphaned() throws Exception {
        table.put(1, "hello", "a");
        syncAll(plainEngine);
        table.put(1, "", "a");
        Verify.Report r = plainVerify(false).run(ALL);
        assertEquals(List.of("id=1"), new ArrayList<>(r.orphaned));
    }

    @Test
    void aChunkKeyWithChunkingOffIsAStray() throws Exception {
        table.put(1, "hello", "a");
        syncAll(plainEngine);
        sink.index.put("id=1#0", new VectorDoc("id=1#0", new float[] {1, 1}, Map.of()));
        Verify v = plainVerify(false);
        Verify.Report r = v.run(ALL);
        assertEquals(List.of("id=1#0"), new ArrayList<>(r.strays));

        v.fix(r, new Resync(table, plainEngine));
        assertFalse(sink.index.containsKey("id=1#0"));
        assertTrue(sink.index.containsKey("id=1"));
    }

    @Test
    void aKeyThatIsNotAKeyvectorKeyIsReportedButNeverDeleted() throws Exception {
        table.put(1, "hello", "a");
        syncAll(plainEngine);
        sink.index.put("garbage", new VectorDoc("garbage", new float[] {1, 1}, Map.of()));
        Verify v = plainVerify(false);
        Verify.Report r = v.run(ALL);
        assertEquals(List.of("garbage"), new ArrayList<>(r.unreadable));
        assertTrue(r.clean(), "an unreadable key is reported, not counted as drift");
        v.fix(r, new Resync(table, plainEngine));
        assertTrue(sink.index.containsKey("garbage"));
    }

    @Test
    void theSampleStopsBothDirections() throws Exception {
        for (long i = 1; i <= 5; i++) {
            table.put(i, "row " + i, "a");
        }
        syncAll(plainEngine);
        Verify.Report r = plainVerify(false).run(new Verify.Options(2, 3, 100, false));
        assertEquals(2, r.rowsChecked);
        assertEquals(3, r.keysChecked);
    }

    // ---- chunked ---------------------------------------------------------------------------

    @Test
    void aSyncedChunkedIndexIsClean() throws Exception {
        table.put(1, words(25), "a");
        table.put(2, "short", "b");
        syncAll(chunkedEngine);
        Verify.Report r = chunkedVerify().run(ALL);
        assertTrue(r.clean(), () -> "stale " + r.stale + " strays " + r.strays);
        assertEquals(4, r.keysChecked);
        assertTrue(r.textCompared, "store-text-as stores the text, so it is compared");
    }

    @Test
    void changedTextIsStaleWhenTheTextIsStored() throws Exception {
        table.put(1, words(5), "a");
        syncAll(chunkedEngine);
        table.put(1, "something else entirely", "a");
        Verify.Report r = chunkedVerify().run(ALL);
        assertEquals(List.of("id=1"), new ArrayList<>(r.stale));
    }

    @Test
    void aChunkPastTheCountAndABareKeyAreStrays() throws Exception {
        table.put(1, words(25), "a");
        syncAll(chunkedEngine);
        sink.index.put("id=1#7", new VectorDoc("id=1#7", new float[] {1, 1}, Map.of()));
        sink.index.put("id=1", new VectorDoc("id=1", new float[] {1, 1}, Map.of()));
        Verify v = chunkedVerify();
        Verify.Report r = v.run(ALL);
        assertEquals(List.of("id=1", "id=1#7"), new ArrayList<>(r.strays));

        v.fix(r, new Resync(table, chunkedEngine));
        assertEquals(List.of("id=1#0", "id=1#1", "id=1#2"), new ArrayList<>(new java.util.TreeSet<>(sink.index.keySet())));
        assertTrue(v.run(ALL).clean());
    }

    @Test
    void aShorterTextLeavesStrayChunksThatFixRemoves() throws Exception {
        table.put(1, words(25), "a");
        syncAll(chunkedEngine);
        table.put(1, words(5), "a");
        Verify v = chunkedVerify();
        Verify.Report r = v.run(ALL);
        assertEquals(List.of("id=1"), new ArrayList<>(r.stale));
        assertEquals(List.of("id=1#1", "id=1#2"), new ArrayList<>(r.strays));

        v.fix(r, new Resync(table, chunkedEngine));
        assertEquals(List.of("id=1#0"), new ArrayList<>(sink.index.keySet()));
        assertTrue(v.run(ALL).clean());
    }
}
