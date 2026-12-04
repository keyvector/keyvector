package dev.keyvector.connector.sink;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.function.Predicate;

import com.datastax.oss.driver.api.core.ConsistencyLevel;
import com.datastax.oss.driver.api.core.CqlIdentifier;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.BoundStatementBuilder;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import com.datastax.oss.driver.api.core.data.CqlVector;
import com.datastax.oss.driver.api.core.metadata.schema.ColumnMetadata;
import com.datastax.oss.driver.api.core.metadata.schema.TableMetadata;
import com.datastax.oss.driver.api.core.type.DataType;
import com.datastax.oss.driver.api.core.type.VectorType;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.keyvector.connector.model.RowKey;

/**
 * Vectors in a companion table in the same Cassandra 5 cluster, searched with Cassandra's own
 * vector index (SAI). One row per vector, keyed by Keyvector's row key:
 *
 * <pre>
 * CREATE TABLE ks.movies_vectors (
 *   kv_key text PRIMARY KEY,      -- the row key, with #n for a chunk
 *   kv_partition text,            -- the source row's partition key, encoded the same way
 *   vector vector&lt;float, N&gt;,
 *   text_hash text,               -- what the vector was made from (see {@link Hashes})
 *   metadata_hash text,
 *   metadata_json text,           -- the metadata as written, with its types
 *   metadata map&lt;text, text&gt;)   -- the same, as text, for filtering
 * </pre>
 *
 * <p>The source table is never written: a write there would come back as a change event and
 * loop. A separate table also means a model migration is simply a second table.
 */
public final class CassandraVectorSink implements VectorSink {

    /** Cassandra's limit on an ANN query's LIMIT. */
    static final int MAX_TOP_K = 1000;
    static final int MAX_IN = 100;
    /** Writes in flight at once; each is one row in its own partition. */
    static final int CONCURRENT_WRITES = 64;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final CqlSession session;
    private final String keyspace;
    private final String table;
    private final List<String> partitionColumns;
    private PreparedStatement insert;
    private PreparedStatement delete;

    /**
     * @param sourceKeyspace the table whose rows these vectors stand for; its partition key is
     *                       read from the schema so each vector records which partition it is in
     */
    public CassandraVectorSink(CqlSession session, String keyspace, String table, String sourceKeyspace, String sourceTable) {
        this.session = session;
        this.keyspace = keyspace;
        this.table = table;
        TableMetadata source = tableMetadata(session, sourceKeyspace, sourceTable)
            .orElseThrow(() -> new IllegalArgumentException("No table " + sourceKeyspace + "." + sourceTable + " visible to this session"));
        List<String> parts = new ArrayList<>();
        source.getPartitionKey().forEach(c -> parts.add(c.getName().asInternal()));
        this.partitionColumns = parts;
    }

    /** The CQL that creates this sink's table and its three indexes, each {@code IF NOT EXISTS}. */
    public static List<String> createStatements(String keyspace, String table, int dimensions) {
        String t = qualified(keyspace, table);
        String prefix = table.length() > 40 ? table.substring(0, 40) : table;
        return List.of(
            "CREATE TABLE IF NOT EXISTS " + t + " ("
                + "kv_key text PRIMARY KEY, kv_partition text, vector vector<float, " + dimensions + ">, "
                + "text_hash text, metadata_hash text, metadata_json text, metadata map<text, text>)",
            "CREATE CUSTOM INDEX IF NOT EXISTS " + prefix + "_vector_idx ON " + t
                + " (vector) USING 'StorageAttachedIndex' WITH OPTIONS = {'similarity_function': 'cosine'}",
            "CREATE CUSTOM INDEX IF NOT EXISTS " + prefix + "_partition_idx ON " + t
                + " (kv_partition) USING 'StorageAttachedIndex'",
            "CREATE CUSTOM INDEX IF NOT EXISTS " + prefix + "_metadata_idx ON " + t
                + " (entries(metadata)) USING 'StorageAttachedIndex'");
    }

    @Override
    public boolean keepsHashes() {
        return true;
    }

    @Override
    public void put(List<VectorDoc> docs) throws Exception {
        PreparedStatement statement = insert();
        Semaphore inFlight = new Semaphore(CONCURRENT_WRITES);
        List<CompletableFuture<?>> writes = new ArrayList<>(docs.size());
        for (VectorDoc d : docs) {
            BoundStatementBuilder b = statement.boundStatementBuilder()
                .setString("kv_key", d.key())
                .setString("kv_partition", partitionOf(d.key()))
                .set("vector", CqlVector.newInstance(boxed(d.vector())), CqlVector.class)
                .setString("metadata_json", JSON.writeValueAsString(d.metadata() == null ? Map.of() : d.metadata()))
                .setMap("metadata", filterable(d.metadata()), String.class, String.class);
            // Left unset rather than null when absent, so no tombstone is written for them.
            if (d.hashes() != null) {
                b.setString("text_hash", d.hashes().text()).setString("metadata_hash", d.hashes().metadata());
            }
            inFlight.acquire();
            writes.add(session.executeAsync(b.build()).toCompletableFuture().whenComplete((r, e) -> inFlight.release()));
        }
        await(writes);
    }

    @Override
    public void delete(List<String> keys) throws Exception {
        PreparedStatement statement = delete();
        Semaphore inFlight = new Semaphore(CONCURRENT_WRITES);
        List<CompletableFuture<?>> writes = new ArrayList<>(keys.size());
        for (String key : keys) {
            inFlight.acquire();
            writes.add(session.executeAsync(statement.bind(key)).toCompletableFuture().whenComplete((r, e) -> inFlight.release()));
        }
        await(writes);
    }

    @Override
    public Map<String, float[]> vectors(List<String> keys) {
        Map<String, float[]> out = new HashMap<>();
        select("kv_key, vector", keys, row -> {
            CqlVector<?> v = row.getObject("vector") instanceof CqlVector<?> cv ? cv : null;
            if (v != null) {
                float[] f = new float[v.size()];
                for (int i = 0; i < f.length; i++) {
                    f[i] = ((Number) v.get(i)).floatValue();
                }
                out.put(row.getString("kv_key"), f);
            }
        });
        return out;
    }

    @Override
    public Map<String, Map<String, Object>> metadata(List<String> keys) {
        Map<String, Map<String, Object>> out = new HashMap<>();
        select("kv_key, metadata_json", keys, row -> out.put(row.getString("kv_key"), readMetadata(row.getString("metadata_json"))));
        return out;
    }

    @Override
    public Map<String, Hashes> hashes(List<String> keys) {
        Map<String, Hashes> out = new HashMap<>();
        select("kv_key, text_hash, metadata_hash", keys, row -> {
            if (row.getString("text_hash") != null) {
                out.put(row.getString("kv_key"), new Hashes(row.getString("text_hash"), row.getString("metadata_hash")));
            }
        });
        return out;
    }

    @Override
    public void listKeys(Predicate<String> consumer) {
        SimpleStatement scan = SimpleStatement.newInstance("SELECT kv_key FROM " + qualified(keyspace, table))
            .setPageSize(1000)
            .setConsistencyLevel(ConsistencyLevel.LOCAL_QUORUM);
        for (Row row : session.execute(scan)) {
            if (!consumer.test(row.getString("kv_key"))) {
                return;
            }
        }
    }

    /**
     * {@code filter} is {@code {"column": value, ...}}: every metadata column equal to its value.
     * Values are compared as text, the way they are stored for filtering.
     */
    @Override
    public List<Hit> query(float[] vector, int topK, Map<String, Object> filter) {
        StringBuilder cql = new StringBuilder("SELECT kv_key, metadata_json, similarity_cosine(vector, ?) AS similarity FROM ")
            .append(qualified(keyspace, table));
        List<Object> values = new ArrayList<>();
        CqlVector<Float> query = CqlVector.newInstance(boxed(vector));
        values.add(query);
        if (filter != null && !filter.isEmpty()) {
            String sep = " WHERE ";
            for (Map.Entry<String, Object> e : new TreeMap<>(filter).entrySet()) {
                String value = filterText(e.getValue());
                if (value == null) {
                    throw new IllegalArgumentException("A Cassandra filter compares each metadata column with one value, as in"
                        + " {\"genre\": \"drama\"}; " + e.getKey() + " has " + e.getValue()
                        + " (operators such as $in and $gt are S3 Vectors' syntax)");
                }
                cql.append(sep).append("metadata[?] = ?");
                values.add(e.getKey());
                values.add(value);
                sep = " AND ";
            }
        }
        cql.append(" ORDER BY vector ANN OF ? LIMIT ?");
        values.add(query);
        values.add(Math.max(1, Math.min(topK, MAX_TOP_K)));

        List<Hit> out = new ArrayList<>();
        PreparedStatement statement = session.prepare(SimpleStatement.newInstance(cql.toString())
            .setConsistencyLevel(ConsistencyLevel.LOCAL_ONE));
        for (Row row : session.execute(statement.bind(values.toArray()))) {
            // similarity_cosine is (1 + cos) / 2; S3 Vectors reports cosine distance, 1 - cos.
            float similarity = row.getFloat("similarity");
            out.add(new Hit(row.getString("kv_key"), 2f - 2f * similarity, readMetadata(row.getString("metadata_json"))));
        }
        return out;
    }

    @Override
    public int dimensions() {
        TableMetadata t = tableMetadata(session, keyspace, table)
            .orElseThrow(() -> new IllegalStateException("No table " + qualified(keyspace, table)
                + "; create it with keyvector create-table"));
        ColumnMetadata column = t.getColumn("vector")
            .orElseThrow(() -> new IllegalStateException(qualified(keyspace, table) + " has no vector column"));
        DataType type = column.getType();
        if (!(type instanceof VectorType v)) {
            throw new IllegalStateException(qualified(keyspace, table) + ".vector is " + type.asCql(true, true) + ", not a vector");
        }
        return v.getDimensions();
    }

    @Override
    public String describe() {
        return "cassandra " + keyspace + "." + table;
    }

    /** The source row's partition key, in row-key form: what {@code kv_partition} holds. */
    String partitionOf(String vectorKey) {
        Map<String, String> key = RowKey.decode(vectorKey);
        Map<String, Object> partition = new LinkedHashMap<>();
        for (String c : partitionColumns) {
            String v = key.get(c);
            if (v == null) {
                throw new IllegalArgumentException("Key " + vectorKey + " has no value for partition key column " + c);
            }
            partition.put(c, v);
        }
        return RowKey.encode(partition);
    }

    /** Scalars as text, for the filterable map; lists and maps cannot be compared that way. */
    static Map<String, String> filterable(Map<String, Object> metadata) {
        Map<String, String> out = new LinkedHashMap<>();
        if (metadata != null) {
            metadata.forEach((k, v) -> {
                String s = filterText(v);
                if (s != null) {
                    out.put(k, s);
                }
            });
        }
        return out;
    }

    static String filterText(Object v) {
        if (v instanceof String || v instanceof Boolean) {
            return v.toString();
        }
        if (v instanceof Number n) {
            // 1999 and 1999.0 are one value to the person filtering.
            double d = n.doubleValue();
            return d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15 ? Long.toString((long) d) : n.toString();
        }
        return null;
    }

    private void select(String columns, List<String> keys, java.util.function.Consumer<Row> each) {
        if (keys.isEmpty()) {
            return;
        }
        String cql = "SELECT " + columns + " FROM " + qualified(keyspace, table) + " WHERE kv_key IN ?";
        PreparedStatement statement = session.prepare(SimpleStatement.newInstance(cql).setConsistencyLevel(ConsistencyLevel.LOCAL_QUORUM));
        for (int i = 0; i < keys.size(); i += MAX_IN) {
            for (Row row : session.execute(statement.bind(new ArrayList<>(keys.subList(i, Math.min(keys.size(), i + MAX_IN)))))) {
                each.accept(row);
            }
        }
    }

    private synchronized PreparedStatement insert() {
        if (insert == null) {
            insert = session.prepare(SimpleStatement.newInstance("INSERT INTO " + qualified(keyspace, table)
                    + " (kv_key, kv_partition, vector, text_hash, metadata_hash, metadata_json, metadata)"
                    + " VALUES (:kv_key, :kv_partition, :vector, :text_hash, :metadata_hash, :metadata_json, :metadata)")
                .setConsistencyLevel(ConsistencyLevel.LOCAL_QUORUM));
        }
        return insert;
    }

    private synchronized PreparedStatement delete() {
        if (delete == null) {
            delete = session.prepare(SimpleStatement.newInstance("DELETE FROM " + qualified(keyspace, table) + " WHERE kv_key = ?")
                .setConsistencyLevel(ConsistencyLevel.LOCAL_QUORUM));
        }
        return delete;
    }

    private static Map<String, Object> readMetadata(String json) {
        if (json == null || json.isEmpty()) {
            return Map.of();
        }
        try {
            return JSON.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (Exception e) {
            throw new IllegalStateException("Stored metadata is not JSON: " + e.getMessage(), e);
        }
    }

    private static void await(List<CompletableFuture<?>> writes) throws Exception {
        try {
            CompletableFuture.allOf(writes.toArray(new CompletableFuture<?>[0])).join();
        } catch (java.util.concurrent.CompletionException e) {
            throw e.getCause() instanceof Exception x ? x : e;
        }
    }

    static java.util.Optional<TableMetadata> tableMetadata(CqlSession session, String keyspace, String table) {
        return session.getMetadata().getKeyspace(CqlIdentifier.fromInternal(keyspace))
            .flatMap(k -> k.getTable(CqlIdentifier.fromInternal(table)));
    }

    static String qualified(String keyspace, String table) {
        return CqlIdentifier.fromInternal(keyspace).asCql(true) + "." + CqlIdentifier.fromInternal(table).asCql(true);
    }

    private static List<Float> boxed(float[] v) {
        List<Float> out = new ArrayList<>(v.length);
        for (float f : v) {
            out.add(f);
        }
        return out;
    }
}
