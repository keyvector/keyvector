package dev.keyvector.connector;

import java.util.List;

import com.typesafe.config.Config;

import dev.keyvector.connector.model.Chunker;
import dev.keyvector.connector.model.MetadataMapper;
import dev.keyvector.connector.model.Planner;
import dev.keyvector.connector.model.TextTemplate;
import dev.keyvector.core.config.KeyspacesConfig;

import static dev.keyvector.core.config.KeyspacesConfig.getConfigValue;

/**
 * Keyvector's own settings, under {@code keyvector.sync}, {@code keyvector.embedder} and
 * {@code keyvector.sink}. Every value can be overridden by an environment variable named after
 * its path without the {@code keyvector.} prefix: {@code keyvector.embedder.url} is
 * {@code EMBEDDER_URL}.
 */
public record Settings(
    String region,
    String keyspace,
    String table,
    List<String> textColumns,
    String textTemplate,
    int maxTextChars,
    List<String> metadataColumns,
    String storeTextAs,
    List<String> keyColumns,
    Planner.EmptyText onEmptyText,
    String embedderType,
    String embedderModel,
    int dimensions,
    String embedderUrl,
    String apiKeyEnv,
    int batchSize,
    int concurrency,
    int requestsPerMinute,
    boolean normalize,
    String documentPrefix,
    String queryPrefix,
    String modelPath,
    String modelRevision,
    String onnxFile,
    int maxTokens,
    int threads,
    String sinkType,
    String vectorBucket,
    String vectorIndex,
    String sinkKeyspace,
    String sinkTable,
    int chunkWords,
    int chunkOverlapWords,
    int maxChunks,
    String rerankModel,
    String rerankModelPath,
    String rerankRevision,
    int rerankCandidates,
    int rerankMaxTokens) {

    public static Settings from(Config c) {
        return read(c, false);
    }

    /** The prefix that names the target a migration moves to. */
    public static final String NEXT = "keyvector.next";

    /**
     * The index a model migration is moving to, from {@code keyvector.next}, or null when no
     * migration is under way. Its {@code embedder} block, when given, replaces the current one
     * whole: a pinned revision, a prefix or a dimension count belongs to one model, and quietly
     * inheriting the old model's would embed with the wrong one. Without it the current
     * embedder is kept (a migration that only re-chunks). {@code sink} and {@code sync} keys
     * fall back to the current ones one at a time, and {@code sink.vector-index} is required:
     * writing two models' vectors into one index is the thing a migration exists to avoid.
     */
    public static Settings next(Config c) {
        if (!section(c, NEXT)) {
            return null;
        }
        Settings current = from(c);
        Settings next = read(c, true);
        boolean cassandra = "cassandra".equals(next.sinkType());
        if (cassandra ? next.sinkTable().isBlank() : next.vectorIndex().isBlank()) {
            throw new IllegalArgumentException((cassandra ? "next.sink.table" : "next.sink.vector-index")
                + " is required: a migration writes to a new, empty index of its own");
        }
        if (next.sinkId().equals(current.sinkId())) {
            String setting = "cassandra".equals(next.sinkType()) ? "next.sink.table" : "next.sink.vector-index";
            throw new IllegalArgumentException(setting + " names the index already in use (" + current.sinkId()
                + "); a migration writes to a new, empty index");
        }
        return next;
    }

    private static Settings read(Config c, boolean next) {
        // Only the AWS pieces need a region (Keyspaces, Bedrock, S3 Vectors); each asks for it.
        String region = getConfigValue(c, "keyvector.stream.region", "", false);
        String keyspace = getConfigValue(c, "keyvector.stream.keyspace-name", "", true);
        String table = getConfigValue(c, "keyvector.stream.table-name", "", true);
        String emb = next && section(c, NEXT + ".embedder") ? NEXT + ".embedder" : "keyvector.embedder";
        Paths p = new Paths(c, next ? NEXT : null);
        return new Settings(
            region,
            keyspace,
            table,
            getConfigValue(c, p.of("sync.text-columns"), List.<String>of(), false),
            getConfigValue(c, p.of("sync.text-template"), "", false),
            getConfigValue(c, p.of("sync.max-text-chars"), 8000, false),
            getConfigValue(c, p.of("sync.metadata-columns"), List.<String>of(), false),
            getConfigValue(c, p.of("sync.store-text-as"), "", false),
            getConfigValue(c, p.of("sync.key-columns"), List.<String>of(), false),
            Planner.EmptyText.valueOf(getConfigValue(c, p.of("sync.on-empty-text"), "delete", false).trim().toUpperCase()),
            getConfigValue(c, emb + ".type", "bedrock", false).trim().toLowerCase(),
            getConfigValue(c, emb + ".model", "amazon.titan-embed-text-v2:0", false),
            getConfigValue(c, emb + ".dimensions", 0, true),
            getConfigValue(c, emb + ".url", "", false),
            getConfigValue(c, emb + ".api-key-env", "", false),
            getConfigValue(c, emb + ".batch-size", 32, false),
            getConfigValue(c, emb + ".concurrency", 4, false),
            getConfigValue(c, emb + ".requests-per-minute", 0, false),
            getConfigValue(c, emb + ".normalize", true, false),
            getConfigValue(c, emb + ".document-prefix", "", false),
            getConfigValue(c, emb + ".query-prefix", "", false),
            getConfigValue(c, emb + ".model-path", "", false),
            getConfigValue(c, emb + ".model-revision", "main", false),
            getConfigValue(c, emb + ".onnx-file", "", false),
            getConfigValue(c, emb + ".max-tokens", 0, false),
            getConfigValue(c, emb + ".threads", 0, false),
            getConfigValue(c, p.of("sink.type"), "s3vectors", false).trim().toLowerCase(),
            getConfigValue(c, p.of("sink.vector-bucket"), "", false),
            getConfigValue(c, next ? NEXT + ".sink.vector-index" : "keyvector.sink.vector-index", "", false),
            getConfigValue(c, p.of("sink.keyspace"), keyspace, false),
            // Like vector-index, never inherited by a migration: two models in one table is what it avoids.
            getConfigValue(c, next ? NEXT + ".sink.table" : "keyvector.sink.table", next ? "" : table + "_vectors", false),
            getConfigValue(c, p.of("sync.chunk-words"), 0, false),
            getConfigValue(c, p.of("sync.chunk-overlap-words"), -1, false),
            getConfigValue(c, p.of("sync.max-chunks"), 100, false),
            getConfigValue(c, "keyvector.rerank.model", "", false),
            getConfigValue(c, "keyvector.rerank.model-path", "", false),
            getConfigValue(c, "keyvector.rerank.model-revision", "main", false),
            getConfigValue(c, "keyvector.rerank.candidates", 50, false),
            getConfigValue(c, "keyvector.rerank.max-tokens", 0, false));
    }

    /** A key under {@code keyvector.next} when it is set there, otherwise the current one. */
    private record Paths(Config c, String next) {
        String of(String key) {
            return next != null && present(c, next + "." + key) ? next + "." + key : "keyvector." + key;
        }
    }

    /** Set in the file, or by a non-blank environment variable (a template may pass ""). */
    static boolean present(Config c, String path) {
        String env = System.getenv(KeyspacesConfig.convertToEnvVarName(path));
        return c.hasPath(path) || (env != null && !env.isBlank());
    }

    /** A block set in the file, or by any non-blank environment variable under it. */
    static boolean section(Config c, String path) {
        if (c.hasPath(path)) {
            return true;
        }
        String prefix = KeyspacesConfig.convertToEnvVarName(path) + "_";
        return System.getenv().entrySet().stream()
            .anyMatch(e -> e.getKey().startsWith(prefix) && !e.getValue().isBlank());
    }

    /** The region, for a piece that runs on AWS; a clear error when none is set. */
    public String requireRegion(String forWhat) {
        if (region == null || region.isBlank()) {
            throw new IllegalArgumentException("stream.region (STREAM_REGION) is required for " + forWhat);
        }
        return region;
    }

    /** The index this configuration writes to, whatever the sink: two equal ids are one index. */
    public String sinkId() {
        return "cassandra".equals(sinkType)
            ? "cassandra " + sinkKeyspace + "." + sinkTable
            : sinkType + " " + vectorBucket + "/" + vectorIndex;
    }

    public Planner planner() {
        Chunker chunker = chunker();
        MetadataMapper metadata = new MetadataMapper(metadataColumns, storeTextAs);
        if (chunker != null) {
            for (String reserved : new String[] {SyncEngine.CHUNK, SyncEngine.CHUNKS}) {
                if (metadata.columns().contains(reserved) || reserved.equals(metadata.textKey())) {
                    throw new IllegalArgumentException(reserved + " is used by Keyvector for chunk numbers; rename the metadata key");
                }
            }
        }
        return new Planner(
            TextTemplate.of(textColumns, textTemplate, maxTextChars),
            metadata,
            onEmptyText,
            chunker == null ? 0 : chunker.keySuffixLength());
    }

    /** Null when chunking is off ({@code sync.chunk-words} is 0). */
    public Chunker chunker() {
        if (chunkWords <= 0) {
            return null;
        }
        int overlap = chunkOverlapWords >= 0 ? chunkOverlapWords : chunkWords / 5;
        return new Chunker(chunkWords, overlap, maxChunks);
    }

    public boolean reranks() {
        return !rerankModel.isBlank() || !rerankModelPath.isBlank();
    }
}
