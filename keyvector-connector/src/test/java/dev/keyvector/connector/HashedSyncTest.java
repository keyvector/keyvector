package dev.keyvector.connector;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

import dev.keyvector.connector.SyncEngineTest.FakeEmbedder;
import dev.keyvector.connector.SyncEngineTest.FakeSink;
import dev.keyvector.connector.model.Change;
import dev.keyvector.connector.model.Chunker;
import dev.keyvector.connector.model.MetadataMapper;
import dev.keyvector.connector.model.Planner;
import dev.keyvector.connector.model.TextTemplate;
import dev.keyvector.connector.sink.CassandraVectorSink;
import dev.keyvector.connector.sink.Hashes;
import dev.keyvector.connector.sink.VectorDoc;

/**
 * A source with no old image (Cassandra's CDC, one event per replica) reports every change as
 * new. With a sink that keeps hashes, an unchanged row must still cost nothing.
 */
class HashedSyncTest {

    /** FakeSink, keeping the hashes it is given, as the Cassandra sink does. */
    static final class HashingSink extends FakeSink {
        final Map<String, Hashes> hashes = new HashMap<>();

        @Override
        public boolean keepsHashes() {
            return true;
        }

        @Override
        public void put(List<VectorDoc> docs) {
            super.put(docs);
            docs.forEach(d -> {
                if (d.hashes() != null) {
                    hashes.put(d.key(), d.hashes());
                }
            });
        }

        @Override
        public void delete(List<String> keys) {
            super.delete(keys);
            keys.forEach(hashes::remove);
        }

        @Override
        public Map<String, Hashes> hashes(List<String> keys) {
            Map<String, Hashes> out = new HashMap<>();
            keys.forEach(k -> {
                if (hashes.containsKey(k)) {
                    out.put(k, hashes.get(k));
                }
            });
            return out;
        }
    }

    private final FakeEmbedder embedder = new FakeEmbedder();
    private final HashingSink sink = new HashingSink();

    private static Planner planner() {
        return new Planner(TextTemplate.of(List.of("body"), null, 100000),
            new MetadataMapper(List.of("tag"), null), Planner.EmptyText.DELETE, 5);
    }

    private final SyncEngine engine = new SyncEngine(planner(), embedder, sink);
    private final SyncEngine chunked = new SyncEngine(planner(), embedder, sink, new Chunker(10, 2, 50));

    private static Map<String, Object> row(String body, String tag) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", 1L);
        m.put("body", body);
        m.put("tag", tag);
        return m;
    }

    /** What a hint-driven source produces: no old image, ever. */
    private static Change seen(String body, String tag) {
        return new Change(Map.of("id", 1L), null, row(body, tag), null);
    }

    @Test
    void theSameRowAgainIsNotEmbeddedOrWritten() throws Exception {
        engine.apply(List.of(seen("hello there", "a")));
        int puts = sink.puts;
        SyncEngine.Result r = engine.apply(List.of(seen("hello there", "a")));
        assertEquals(0, r.embedded());
        assertEquals(1, r.unchanged());
        assertEquals(puts, sink.puts, "nothing to write");
        assertEquals(List.of("hello there"), embedder.seen);
    }

    @Test
    void onlyTheMetadataMovedReusesTheVector() throws Exception {
        engine.apply(List.of(seen("hello there", "a")));
        SyncEngine.Result r = engine.apply(List.of(seen("hello there", "b")));
        assertEquals(1, r.reused());
        assertEquals(0, r.embedded());
        assertEquals("b", sink.index.get("id=1").metadata().get("tag"));
        assertEquals(List.of("hello there"), embedder.seen);
    }

    @Test
    void changedTextIsEmbedded() throws Exception {
        engine.apply(List.of(seen("hello there", "a")));
        SyncEngine.Result r = engine.apply(List.of(seen("goodbye", "a")));
        assertEquals(1, r.embedded());
        assertEquals(List.of("hello there", "goodbye"), embedder.seen);
    }

    @Test
    void everyWrittenVectorCarriesItsHashes() throws Exception {
        engine.apply(List.of(seen("hello there", "a")));
        engine.apply(List.of(seen("hello there", "b")));
        Hashes h = sink.hashes.get("id=1");
        assertNotNull(h, "a reused vector is rewritten with the new metadata's hash");
        engine.apply(List.of(seen("hello there", "b")));
        assertEquals(List.of("hello there"), embedder.seen, "the rewrite recorded the new metadata");
    }

    @Test
    void aSinkWithoutHashesEmbedsAsBefore() throws Exception {
        FakeSink plain = new FakeSink();
        SyncEngine e = new SyncEngine(planner(), embedder, plain);
        e.apply(List.of(seen("hello there", "a")));
        e.apply(List.of(seen("hello there", "a")));
        assertEquals(2, embedder.seen.size(), "no hashes, no way to know");
        assertNull(plain.index.get("id=1").hashes(), "nothing to store them in");
    }

    @Test
    void theSameLongRowAgainIsNotEmbedded() throws Exception {
        String text = "one two three four five six seven eight nine ten. eleven twelve thirteen fourteen fifteen sixteen.";
        chunked.apply(List.of(seen(text, "a")));
        int embeddedOnce = embedder.seen.size();
        assertTrue(embeddedOnce > 1, "chunked");
        assertNotNull(sink.hashes.get("id=1#0"), "the hash is on chunk 0");
        assertNull(sink.hashes.get("id=1#1"));

        SyncEngine.Result r = chunked.apply(List.of(seen(text, "a")));
        assertEquals(1, r.unchanged());
        assertEquals(embeddedOnce, embedder.seen.size());

        r = chunked.apply(List.of(seen(text, "b")));
        assertEquals(1, r.reused());
        assertEquals(embeddedOnce, embedder.seen.size());
        assertEquals("b", sink.index.get("id=1#1").metadata().get("tag"), "every chunk gets the new metadata");
    }

    @Test
    void splittingTheSameTextAnotherWayIsAChange() throws Exception {
        String text = "one two three four five six seven eight nine ten. eleven twelve thirteen fourteen fifteen sixteen.";
        chunked.apply(List.of(seen(text, "a")));
        int before = embedder.seen.size();
        SyncEngine resplit = new SyncEngine(planner(), embedder, sink, new Chunker(12, 0, 50));
        SyncEngine.Result r = resplit.apply(List.of(seen(text, "a")));
        assertEquals(1, r.embedded(), "other chunks are other vectors");
        assertTrue(embedder.seen.size() > before);
    }

    @Test
    void aDeleteStillDeletes() throws Exception {
        engine.apply(List.of(seen("hello there", "a")));
        engine.apply(List.of(new Change(Map.of("id", 1L), null, null, null)));
        assertFalse(sink.index.containsKey("id=1"));
        assertFalse(sink.hashes.containsKey("id=1"));
    }

    // Settings for Cassandra

    private static final String CASSANDRA = String.join("\n",
        "keyvector.stream { keyspace-name = media, table-name = movies }",
        "keyvector.sync { text-columns = [title] }",
        "keyvector.embedder { type = local, model = m, dimensions = 384 }",
        "keyvector.sink { type = cassandra }");

    @Test
    void cassandraNeedsNoRegionAndNamesItsTable() {
        Settings s = Settings.from(ConfigFactory.parseString(CASSANDRA));
        assertEquals("", s.region());
        assertEquals("media", s.sinkKeyspace());
        assertEquals("movies_vectors", s.sinkTable());
        assertEquals("cassandra media.movies_vectors", s.sinkId());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> s.requireRegion("bedrock"));
        assertTrue(e.getMessage().contains("stream.region"));
    }

    @Test
    void aCassandraMigrationNeedsATableOfItsOwn() {
        assertThrows(IllegalArgumentException.class, () -> Settings.next(ConfigFactory.parseString(CASSANDRA
            + "\nkeyvector.next.embedder { type = local, model = n, dimensions = 768 }")), "no table named");
        assertThrows(IllegalArgumentException.class, () -> Settings.next(ConfigFactory.parseString(CASSANDRA
            + "\nkeyvector.next { embedder { type = local, model = n, dimensions = 768 }, sink.table = movies_vectors }")),
            "the table in use");
        Settings next = Settings.next(ConfigFactory.parseString(CASSANDRA
            + "\nkeyvector.next { embedder { type = local, model = n, dimensions = 768 }, sink.table = movies_bge }"));
        assertEquals("movies_bge", next.sinkTable());
        assertEquals(768, next.dimensions());
    }

    @Test
    void theCompanionTableIsWhatTheSinkWrites() {
        List<String> cql = CassandraVectorSink.createStatements("media", "movies_vectors", 384);
        assertEquals(4, cql.size());
        assertTrue(cql.get(0).contains("vector vector<float, 384>"));
        assertTrue(cql.get(1).contains("'similarity_function': 'cosine'"));
        assertTrue(cql.get(2).contains("(kv_partition)"));
        assertTrue(cql.get(3).contains("(entries(metadata))"));
        cql.forEach(s -> assertTrue(s.contains("IF NOT EXISTS"), "running create-table twice is harmless"));
    }
}
