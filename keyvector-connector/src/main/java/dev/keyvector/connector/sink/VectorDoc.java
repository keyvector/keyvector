package dev.keyvector.connector.sink;

import java.util.Map;

/**
 * One vector to write.
 *
 * @param hashes what it was made from, for a sink that {@linkplain VectorSink#keepsHashes() keeps
 *               it}; null otherwise, and on every chunk but chunk 0
 */
public record VectorDoc(String key, float[] vector, Map<String, Object> metadata, Hashes hashes) {

    public VectorDoc(String key, float[] vector, Map<String, Object> metadata) {
        this(key, vector, metadata, null);
    }
}
