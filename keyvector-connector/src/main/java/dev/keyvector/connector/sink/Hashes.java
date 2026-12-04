package dev.keyvector.connector.sink;

/**
 * What a stored vector was made from, for a sink that keeps it: a hash of the text that was
 * embedded and a hash of the metadata written with it.
 *
 * <p>A source with no reliable old image (Cassandra's CDC) cannot tell the planner what a row
 * looked like before, so without these every change would be embedded again. With them, a
 * change whose text hashes the same as the stored vector's is not embedded: it is skipped
 * outright when the metadata matches too, or rewritten with the stored vector when only the
 * metadata moved.
 *
 * @param text     SHA-256 of the rendered text (and, for a chunked row, how it was split)
 * @param metadata SHA-256 of the metadata, written in a canonical order
 */
public record Hashes(String text, String metadata) {
}
