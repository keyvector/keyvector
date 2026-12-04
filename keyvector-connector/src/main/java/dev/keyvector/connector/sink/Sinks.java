package dev.keyvector.connector.sink;

import java.util.function.Supplier;

import com.datastax.oss.driver.api.core.CqlSession;

import dev.keyvector.connector.Settings;

public final class Sinks {

    private Sinks() {
    }

    /**
     * @param session the CQL session a Cassandra sink writes through, opened on first use; it
     *                belongs to the caller, who closes it. May be null where no session exists
     *                (the Keyspaces stream), and then only S3 Vectors is available.
     */
    public static VectorSink create(Settings s, Supplier<CqlSession> session) {
        switch (s.sinkType()) {
            case "s3vectors":
                if (s.vectorBucket().isBlank() || s.vectorIndex().isBlank()) {
                    throw new IllegalArgumentException("sink.type = s3vectors needs sink.vector-bucket and sink.vector-index");
                }
                return new S3VectorsSink(s.vectorBucket(), s.vectorIndex(), s.requireRegion("sink.type = s3vectors"));
            case "cassandra":
                if (s.sinkTable().isBlank()) {
                    throw new IllegalArgumentException("sink.type = cassandra needs sink.table");
                }
                if (session == null) {
                    throw new IllegalArgumentException("sink.type = cassandra writes to a Cassandra 5 cluster, which the Keyspaces"
                        + " stream does not connect to; Keyspaces has no vector type, so use s3vectors there");
                }
                return new CassandraVectorSink(session.get(), s.sinkKeyspace(), s.sinkTable(), s.keyspace(), s.table());
            default:
                throw new IllegalArgumentException("sink.type must be s3vectors or cassandra (OpenSearch and DynamoDB are on the roadmap); got "
                    + s.sinkType());
        }
    }
}
