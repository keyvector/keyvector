package dev.keyvector.connector;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import dev.keyvector.connector.SyncEngineTest.FakeEmbedder;
import dev.keyvector.connector.SyncEngineTest.FakeSink;
import dev.keyvector.connector.embed.Embedder;
import dev.keyvector.connector.model.Change;
import dev.keyvector.connector.model.Chunker;
import dev.keyvector.connector.model.MetadataMapper;
import dev.keyvector.connector.model.Planner;
import dev.keyvector.connector.model.TextTemplate;
import dev.keyvector.core.metrics.SyncMetrics;

/** A model migration: every change written to the current index and to the next one. */
class MigrationTest {

    /** The new model: three dimensions, so a vector says which model made it. */
    static final class NewModel implements Embedder {
        final List<String> seen = new ArrayList<>();

        @Override
        public List<float[]> embedDocuments(List<String> texts) {
            seen.addAll(texts);
            List<float[]> out = new ArrayList<>();
            texts.forEach(t -> out.add(new float[] {t.length(), 2, 3}));
            return out;
        }

        @Override
        public float[] embedQuery(String text) {
            return new float[] {text.length(), 2, 3};
        }

        @Override
        public String describe() {
            return "new model";
        }
    }

    private static Planner planner() {
        return new Planner(TextTemplate.of(List.of("body"), null, 1000),
            new MetadataMapper(List.of("tag"), null), Planner.EmptyText.DELETE);
    }

    private final FakeEmbedder oldModel = new FakeEmbedder();
    private final FakeSink oldIndex = new FakeSink();
    private final NewModel newModel = new NewModel();
    private final FakeSink newIndex = new FakeSink();
    private final SyncEngine engine = new SyncEngine(planner(), oldModel, oldIndex)
        .alsoWriting(new SyncEngine(planner(), newModel, newIndex));

    private static Map<String, Object> row(String body, String tag) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("body", body);
        m.put("tag", tag);
        return m;
    }

    @Test
    void everyChangeReachesBothIndexesEachWithItsOwnModel() throws Exception {
        engine.apply(List.of(new Change(Map.of("id", 1L), null, row("hello", "a"), "1"),
            new Change(Map.of("id", 2L), null, row("bye", "a"), "2")));
        assertEquals(2, oldIndex.vectors(List.of("id=1")).get("id=1").length);
        assertEquals(3, newIndex.vectors(List.of("id=1")).get("id=1").length);
        assertEquals(oldIndex.index.keySet(), newIndex.index.keySet());

        engine.apply(List.of(new Change(Map.of("id", 1L), row("hello", "a"), row("hello", "b"), "3"),
            new Change(Map.of("id", 2L), row("bye", "a"), null, "4")));
        assertEquals("b", newIndex.index.get("id=1").metadata().get("tag"));
        assertEquals(3, newIndex.index.get("id=1").vector().length, "a reused vector is the new index's own");
        assertFalse(newIndex.index.containsKey("id=2"), "a delete reaches the new index too");
        assertEquals(List.of("hello", "bye"), newModel.seen, "a tag change re-embeds in neither index");
    }

    @Test
    void aFailureInTheNextIndexFailsTheBatchAndTheRetryFinishesBoth() throws Exception {
        List<Change> batch = List.of(new Change(Map.of("id", 1L), null, row("x", "a"), "1"));
        newIndex.failPuts = true;
        assertThrows(IllegalStateException.class, () -> engine.apply(batch),
            "the stream must not checkpoint past a change the new index missed");
        assertTrue(oldIndex.index.containsKey("id=1"), "the index serving queries is written first");

        newIndex.failPuts = false;
        engine.apply(batch);
        assertTrue(newIndex.index.containsKey("id=1"));
        assertEquals(1, oldIndex.index.size());
    }

    @Test
    void aBatchIsCountedOnceEvenWhenTheNextIndexMadeItRetry() throws Exception {
        SyncMetrics.get().snapshot();
        List<Change> batch = List.of(new Change(Map.of("id", 1L), null, row("x", "a"), "1"));
        newIndex.failPuts = true;
        assertThrows(IllegalStateException.class, () -> engine.apply(batch));
        newIndex.failPuts = false;
        engine.apply(batch);
        assertEquals(1L, SyncMetrics.get().snapshot().get(SyncMetrics.EMBEDDED),
            "counted for the index in use, once, and not again for the next index");
    }

    @Test
    void theNextIndexCanBeChunkedWhenTheCurrentOneIsNot() throws Exception {
        SyncEngine rechunk = new SyncEngine(planner(), oldModel, oldIndex)
            .alsoWriting(new SyncEngine(planner(), newModel, newIndex, new Chunker(10, 0, 10)));
        rechunk.apply(List.of(new Change(Map.of("id", 1L), null, row("a b c d e f g h i j k l m n o", "a"), "1")));
        assertTrue(oldIndex.index.containsKey("id=1"));
        assertTrue(newIndex.index.containsKey("id=1#0"));
        assertTrue(newIndex.index.containsKey("id=1#1"));
        assertFalse(newIndex.index.containsKey("id=1"));
    }

    @Test
    void aMigrationHasExactlyOneNextIndex() {
        assertTrue(engine.migrating());
        assertThrows(IllegalStateException.class,
            () -> engine.alsoWriting(new SyncEngine(planner(), newModel, new FakeSink())));
    }

    // Settings

    private static final String BASE = String.join("\n",
        "keyvector.stream { region = us-east-1, keyspace-name = media, table-name = movies }",
        "keyvector.sync { text-columns = [title, overview], metadata-columns = [genre] }",
        "keyvector.embedder { type = local, model = \"sentence-transformers/all-MiniLM-L6-v2\",",
        "  model-revision = abc123, dimensions = 384, query-prefix = \"q: \" }",
        "keyvector.sink { vector-bucket = vectors, vector-index = movies }");

    private static Config conf(String extra) {
        return ConfigFactory.parseString(BASE + "\n" + extra);
    }

    @Test
    void noNextBlockMeansNoMigration() {
        assertNull(Settings.next(conf("")));
    }

    @Test
    void theNextEmbedderReplacesTheCurrentOneWhole() {
        Settings next = Settings.next(conf(String.join("\n",
            "keyvector.next.embedder { type = local, model = \"BAAI/bge-small-en-v1.5\", dimensions = 384 }",
            "keyvector.next.sink.vector-index = movies-bge")));
        assertEquals("BAAI/bge-small-en-v1.5", next.embedderModel());
        assertEquals("main", next.modelRevision(), "the old model's pinned commit must not carry over");
        assertEquals("", next.queryPrefix(), "nor its query prefix");
        assertEquals("movies-bge", next.vectorIndex());
        assertEquals("vectors", next.vectorBucket(), "sink keys fall back to the current ones");
        assertEquals(List.of("title", "overview"), next.textColumns(), "and so do sync keys");
    }

    @Test
    void withoutANextEmbedderTheCurrentModelIsKept() {
        Settings next = Settings.next(conf(String.join("\n",
            "keyvector.next.sync.chunk-words = 150",
            "keyvector.next.sink.vector-index = movies-chunked")));
        assertEquals("abc123", next.modelRevision());
        assertEquals("q: ", next.queryPrefix());
        assertEquals(150, next.chunkWords());
        assertNotNull(next.chunker());
        assertNull(Settings.from(conf("")).chunker(), "the current index is untouched");
    }

    @Test
    void theNextIndexMustBeANewOne() {
        assertThrows(IllegalArgumentException.class, () -> Settings.next(conf(
            "keyvector.next.embedder { type = bedrock, dimensions = 1024 }")), "no index named");
        assertThrows(IllegalArgumentException.class, () -> Settings.next(conf(String.join("\n",
            "keyvector.next.embedder { type = bedrock, dimensions = 1024 }",
            "keyvector.next.sink.vector-index = movies"))), "two models in one index");
        assertNotNull(Settings.next(conf(String.join("\n",
            "keyvector.next.embedder { type = bedrock, dimensions = 1024 }",
            "keyvector.next.sink { vector-bucket = other, vector-index = movies }"))),
            "the same index name in another bucket is another index");
    }
}
