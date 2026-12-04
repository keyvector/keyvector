package dev.keyvector.connector.sink;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.datastax.oss.driver.api.core.CqlSession;

/**
 * The pure parts always run. The rest runs against a real Cassandra 5 when
 * {@code KEYVECTOR_CASSANDRA} names one ({@code host:port:datacenter}, for example
 * {@code 127.0.0.1:9042:datacenter1}), because the CQL - vector types, the ANN query, filters on
 * map entries - is exactly what a fake cannot check.
 */
class CassandraVectorSinkTest {

    static CqlSession session;
    static CassandraVectorSink sink;

    @BeforeAll
    static void connect() {
        String target = System.getenv("KEYVECTOR_CASSANDRA");
        if (target == null || target.isBlank()) {
            return;
        }
        String[] p = target.split(":");
        session = CqlSession.builder().addContactPoint(new InetSocketAddress(p[0], Integer.parseInt(p[1])))
            .withLocalDatacenter(p[2]).build();
        session.execute("CREATE KEYSPACE IF NOT EXISTS kv_test WITH replication = {'class':'SimpleStrategy','replication_factor':1}");
        session.execute("DROP TABLE IF EXISTS kv_test.events_vectors");
        session.execute("CREATE TABLE IF NOT EXISTS kv_test.events (tenant text, day int, id int, body text, PRIMARY KEY ((tenant, day), id))");
        for (String cql : CassandraVectorSink.createStatements("kv_test", "events_vectors", 3)) {
            session.execute(cql);
        }
        session.refreshSchema();
        sink = new CassandraVectorSink(session, "kv_test", "events_vectors", "kv_test", "events");
    }

    @AfterAll
    static void close() {
        if (session != null) {
            session.close();
        }
    }

    private static void needsCassandra() {
        assumeTrue(sink != null, "set KEYVECTOR_CASSANDRA=host:port:datacenter to run against Cassandra 5");
    }

    private static Map<String, Object> meta(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void filterTextIsHowAPersonWritesTheValue() {
        assertEquals("1999", CassandraVectorSink.filterText(1999L));
        assertEquals("1999", CassandraVectorSink.filterText(1999.0));
        assertEquals("2.5", CassandraVectorSink.filterText(2.5));
        assertEquals("true", CassandraVectorSink.filterText(true));
        assertNull(CassandraVectorSink.filterText(List.of("a")), "a list cannot be compared as one value");
        assertEquals(Map.of("genre", "drama"), CassandraVectorSink.filterable(meta("genre", "drama", "tags", List.of("x"))));
    }

    @Test
    void writesReadsAndForgets() throws Exception {
        needsCassandra();
        String a = "day=1&id=1&tenant=acme";
        String b = "day=1&id=2&tenant=acme";
        sink.put(List.of(
            new VectorDoc(a, new float[] {1, 0, 0}, meta("genre", "drama", "year", 1999), new Hashes("t1", "m1")),
            new VectorDoc(b, new float[] {0, 1, 0}, meta("genre", "comedy", "year", 2005))));
        assertArrayEquals(new float[] {1, 0, 0}, sink.vectors(List.of(a, b, "id=404")).get(a));
        assertEquals(meta("genre", "drama", "year", 1999), sink.metadata(List.of(a)).get(a), "types survive the round trip");
        assertEquals(new Hashes("t1", "m1"), sink.hashes(List.of(a, b)).get(a));
        assertFalse(sink.hashes(List.of(b)).containsKey(b), "no hashes written, none reported");
        assertEquals(3, sink.dimensions());

        List<String> listed = new ArrayList<>();
        sink.listKeys(listed::add);
        assertTrue(listed.containsAll(List.of(a, b)));

        sink.delete(List.of(a, b));
        assertTrue(sink.metadata(List.of(a, b)).isEmpty());
    }

    @Test
    void searchesNearestFirstAndFilters() throws Exception {
        needsCassandra();
        sink.put(List.of(
            new VectorDoc("day=2&id=1&tenant=acme", new float[] {1, 0, 0}, meta("genre", "drama", "year", 1999)),
            new VectorDoc("day=2&id=2&tenant=acme", new float[] {0.9f, 0.1f, 0}, meta("genre", "comedy", "year", 2005)),
            new VectorDoc("day=2&id=3&tenant=acme", new float[] {0, 0, 1}, meta("genre", "drama", "year", 2005))));
        List<Hit> hits = sink.query(new float[] {1, 0, 0}, 3, null);
        assertEquals("day=2&id=1&tenant=acme", hits.get(0).key());
        assertEquals(0f, hits.get(0).distance(), 1e-5, "identical is distance 0, as on S3 Vectors");
        assertEquals("day=2&id=3&tenant=acme", hits.get(2).key());
        assertEquals(1f, hits.get(2).distance(), 1e-5, "orthogonal is distance 1");

        List<Hit> drama = sink.query(new float[] {1, 0, 0}, 3, Map.of("genre", "drama", "year", 2005));
        assertEquals(1, drama.size());
        assertEquals("day=2&id=3&tenant=acme", drama.get(0).key());

        assertThrows(IllegalArgumentException.class, () -> sink.query(new float[] {1, 0, 0}, 3, Map.of("year", Map.of("$gt", 2000))));
    }

    @Test
    void eachVectorRecordsItsSourcePartition() {
        needsCassandra();
        assertEquals("day=7&tenant=acme", sink.partitionOf("day=7&id=3&tenant=acme#2"), "chunks belong to their row's partition");
    }
}
