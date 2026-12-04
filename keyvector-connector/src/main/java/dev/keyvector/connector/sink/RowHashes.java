package dev.keyvector.connector.sink;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/** Builds the {@link Hashes} a sink stores with a vector. */
public final class RowHashes {

    private static final ObjectMapper CANONICAL = new ObjectMapper()
        .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private RowHashes() {
    }

    /**
     * @param splitBy how the text is chunked ({@code Chunker.signature()}), or null when it is
     *                not: the same text split another way is a different set of vectors
     */
    public static Hashes of(String text, Map<String, Object> metadata, String splitBy) {
        return new Hashes(sha256((splitBy == null ? "" : splitBy + "\n") + text), metadataHash(metadata));
    }

    static String metadataHash(Map<String, Object> metadata) {
        try {
            return sha256(CANONICAL.writeValueAsString(metadata == null ? Map.of() : new TreeMap<>(metadata)));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Metadata cannot be written as JSON: " + e.getMessage(), e);
        }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
