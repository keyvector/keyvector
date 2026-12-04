package dev.keyvector.app;

import com.datastax.oss.driver.api.core.CqlSession;

import dev.keyvector.connector.Settings;
import dev.keyvector.connector.backfill.KeyspacesRows;
import dev.keyvector.connector.embed.Embedder;
import dev.keyvector.connector.embed.Embedders;
import dev.keyvector.connector.sink.CassandraSchema;
import dev.keyvector.connector.sink.Sinks;
import dev.keyvector.connector.sink.VectorSink;
import dev.keyvector.core.config.KeyspacesConfig;
import dev.keyvector.core.helpers.StreamLocator;

/**
 * {@code keyvector check}: every way the configuration can be wrong, found before anything
 * runs. Reads only - embeds one sentence, reads the index and the table's schema.
 */
final class Check {

    private Check() {
    }

    static boolean run(KeyspacesConfig config, Settings s) {
        boolean ok = true;
        ok &= step("text and metadata settings", () -> {
            s.planner();
            var chunker = s.chunker();
            return (s.textColumns().isEmpty() ? "template " + s.textTemplate() : "columns " + s.textColumns())
                + (chunker == null ? "" : ", chunks of " + s.chunkWords() + " words (up to " + chunker.maxChunks() + " a row)");
        });
        boolean cassandra = "cassandra".equals(s.sinkType());
        if (cassandra) {
            ok &= step("Cassandra version", () -> {
                String version = config.getOrCreateCqlSession().execute("SELECT release_version FROM system.local").one().getString(0);
                if (majorVersion(version) < 5) {
                    throw new IllegalStateException("the cluster runs Cassandra " + version
                        + "; vectors and their index (SAI) need 5.0 or later");
                }
                return version;
            });
        } else ok &= step("CDC stream", () -> {
            var stream = StreamLocator.find(config.getOrCreateKeyspacesStreamsClient(), s.keyspace(), s.table(), config.getStreamName())
                .orElseThrow(() -> new IllegalStateException("no enabled stream on " + s.keyspace() + "." + s.table()
                    + "; enable it with ALTER TABLE ... WITH cdc = true"));
            StreamLocator.requireNewImages(stream.streamViewType());
            return stream.streamArn() + " (" + stream.streamViewType() + ")";
        });
        ok &= step("table", () -> {
            try (CqlSession session = config.getOrCreateCqlSession()) {
                return "primary key " + new KeyspacesRows(session, s.keyspace(), s.table()).primaryKeyColumns();
            }
        });
        ok &= target(config, "", s);
        Settings[] next = {null};
        boolean nextRead = step("model migration (keyvector.next)", () -> {
            next[0] = Settings.next(config.getConfig());
            return next[0] == null ? "none under way"
                : "also writing to " + next[0].sinkId() + " with " + next[0].embedderModel();
        });
        ok &= nextRead;
        if (nextRead && next[0] != null) {
            Settings n = next[0];
            ok &= step("next text and metadata settings", () -> {
                n.planner();
                return n.chunker() == null ? "one vector per row" : "chunks of " + n.chunkWords() + " words";
            });
            ok &= target(config, "next ", n);
        }
        if (s.reranks()) {
            ok &= step("reranker", () -> {
                try (var r = Embedders.reranker(s)) {
                    float[] sc = r.score("Keyvector configuration check", java.util.List.of("configuration check", "unrelated text"));
                    if (!(sc[0] > sc[1])) {
                        throw new IllegalStateException(r.describe() + " ranked an unrelated text first; is this a reranker?");
                    }
                    return r.describe() + ", " + s.rerankCandidates() + " candidates";
                }
            });
        }
        System.out.println(ok ? "\nAll checks passed." : "\nSome checks failed.");
        return ok;
    }

    static int majorVersion(String version) {
        try {
            return Integer.parseInt(version.trim().split("\\.")[0]);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** The embedder and the index of one target: the current one, or a migration's next. */
    private static boolean target(KeyspacesConfig config, String label, Settings s) {
        boolean ok = step(label + "embedder", () -> {
            try (Embedder e = Embedders.create(s)) {
                int n = e.embedDocuments(java.util.List.of("Keyvector configuration check")).get(0).length;
                if (n != s.dimensions()) {
                    throw new IllegalStateException(e.describe() + " returned " + n + " dimensions, dimensions is set to " + s.dimensions());
                }
                return e.describe() + ", " + n + " dimensions";
            }
        });
        ok &= step(label + "vector index", () -> {
            try (VectorSink sink = Sinks.create(s, config::getOrCreateCqlSession)) {
                if ("cassandra".equals(s.sinkType())) {
                    CassandraSchema.require(config.getOrCreateCqlSession(), s);
                }
                int d = sink.dimensions();
                if (d != s.dimensions()) {
                    throw new IllegalStateException(sink.describe() + " has " + d + " dimensions, the embedder's dimensions is " + s.dimensions());
                }
                return sink.describe() + ", " + d + " dimensions";
            }
        });
        return ok;
    }

    interface Step {
        String run() throws Exception;
    }

    private static boolean step(String name, Step step) {
        try {
            System.out.println("ok    " + name + ": " + step.run());
            return true;
        } catch (Exception e) {
            System.out.println("FAIL  " + name + ": " + e.getMessage());
            return false;
        }
    }
}
