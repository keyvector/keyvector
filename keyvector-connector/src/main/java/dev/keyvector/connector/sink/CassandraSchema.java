package dev.keyvector.connector.sink;

import java.util.ArrayList;
import java.util.List;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.metadata.schema.IndexMetadata;
import com.datastax.oss.driver.api.core.metadata.schema.TableMetadata;

import dev.keyvector.connector.Settings;

/** The companion table a Cassandra sink needs, and whether it is there. */
public final class CassandraSchema {

    /** What each index covers, as Cassandra reports an index's target. */
    static final List<String> INDEXED = List.of("vector", "kv_partition", "entries(metadata)");

    private CassandraSchema() {
    }

    /** The CQL that creates the table and its indexes for {@code s}, each {@code IF NOT EXISTS}. */
    public static List<String> statements(Settings s) {
        return CassandraVectorSink.createStatements(s.sinkKeyspace(), s.sinkTable(), s.dimensions());
    }

    /**
     * Throws, naming what is missing and the CQL that creates it, unless the table and all three
     * indexes exist. Without the vector index a query fails; without the partition index a
     * partition delete cannot find its vectors; without the metadata index a filter fails.
     */
    public static void require(CqlSession session, Settings s) {
        String name = CassandraVectorSink.qualified(s.sinkKeyspace(), s.sinkTable());
        TableMetadata t = CassandraVectorSink.tableMetadata(session, s.sinkKeyspace(), s.sinkTable()).orElse(null);
        if (t == null) {
            throw new IllegalStateException("no table " + name + "; run keyvector create-table, or:\n"
                + String.join(";\n", statements(s)) + ";");
        }
        List<String> missing = new ArrayList<>(INDEXED);
        for (IndexMetadata index : t.getIndexes().values()) {
            missing.remove(normalise(index.getTarget()));
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(name + " has no index on " + String.join(", ", missing)
                + "; run keyvector create-table, which adds what is missing");
        }
    }

    static String normalise(String target) {
        return target == null ? "" : target.replace("\"", "").replace(" ", "").toLowerCase();
    }
}
