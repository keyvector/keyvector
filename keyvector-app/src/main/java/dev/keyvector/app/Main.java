package dev.keyvector.app;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.datastax.oss.driver.api.core.CqlSession;

import dev.keyvector.connector.Settings;
import dev.keyvector.connector.SyncEngine;
import dev.keyvector.connector.backfill.Backfill;
import dev.keyvector.connector.backfill.KeyspacesRows;
import dev.keyvector.connector.backfill.Redrive;
import dev.keyvector.connector.backfill.Resync;
import dev.keyvector.connector.backfill.Verify;
import dev.keyvector.connector.embed.Embedder;
import dev.keyvector.connector.embed.Embedders;
import dev.keyvector.connector.embed.local.LocalEmbedder;
import dev.keyvector.connector.embed.local.LocalReranker;
import dev.keyvector.connector.embed.local.ModelFiles;
import dev.keyvector.connector.model.Planner;
import dev.keyvector.connector.query.KeyvectorQuery;
import dev.keyvector.connector.query.Reranker;
import dev.keyvector.connector.sink.CassandraSchema;
import dev.keyvector.connector.sink.Sinks;
import dev.keyvector.connector.sink.VectorSink;
import dev.keyvector.core.config.KeyspacesConfig;
import dev.keyvector.core.helpers.AWSHelpers;
import dev.keyvector.core.metrics.CloudWatchPublisher;
import dev.keyvector.core.metrics.SyncMetrics;
import dev.keyvector.core.scheduler.KCLScheduler;
import software.amazon.kinesis.coordinator.Scheduler;

/** The {@code keyvector} command. */
public final class Main {

    private static final Logger logger = LoggerFactory.getLogger(Main.class);
    static final long SHUTDOWN_TIMEOUT_SECONDS = 30;

    static final String USAGE = String.join("\n",
        "Usage: keyvector <command> [--config keyvector.conf] [options]",
        "",
        "Commands:",
        "  run                       Follow the table's CDC stream and keep the vector index in sync",
        "  backfill                  Index the rows the table already had",
        "      --page-size N           rows per CQL page (default 500)",
        "      --batch-size N          rows per embedding batch (default 100)",
        "      --limit N               stop after N rows",
        "      --skip-existing         leave rows that already have a vector (to resume a backfill)",
        "      --next                  fill the index a model migration is moving to (keyvector.next)",
        "  resync KEY [KEY...]       Re-read these rows from the table and fix their vectors",
        "  redrive [--queue-url U]   Resync every row parked in the dead-letter queue",
        "  verify                    Compare the index with the table and report drift (exit 1 if any)",
        "      --sample N              rows to check, and vector keys to trace back (default 1000)",
        "      --all                   check every row and every vector key",
        "      --vectors               also re-embed the sampled rows and compare with the stored vectors",
        "      --fix                   resync the rows found out of step, and delete stray keys",
        "      --next                  check the index a model migration is moving to instead",
        "  query TEXT                Semantic search; prints one JSON line per hit",
        "      --top-k N               results (default 10, at most 100)",
        "      --filter JSON           metadata filter, e.g. '{\"genre\":\"drama\"}' (S3 Vectors also takes operators)",
        "      --no-rows               return keys and metadata without reading Keyspaces",
        "      --no-rerank             rank by vector distance even when rerank.model is set",
        "      --next                  search the index a model migration is moving to, with its model",
        "  check                     Validate the configuration without writing anything",
        "  create-table [--next]     Create the companion table and indexes for sink.type = cassandra",
        "  fetch-model REPO          Download a Hugging Face model for embedder.type = local into the cache",
        "      --revision R            commit hash or branch (default main; pin a hash in production)",
        "      --reranker              the repo is a reranker (rerank.model), not an embedding model",
        "",
        "While keyvector.next is set (a model migration), run, resync and redrive write every change",
        "to both indexes. The config file defaults to $APPLICATION_CONF_LOCATION, then ./keyvector.conf.");

    private Main() {
    }

    public static void main(String[] argv) throws Exception {
        Args args = Args.parse(argv);
        if (args.command == null || args.has("help") || "help".equals(args.command)) {
            System.out.println(USAGE);
            return;
        }
        if ("fetch-model".equals(args.command)) {
            // Needs no config file: used at image build time to bake a model in.
            if (args.positional.size() != 1) {
                throw new IllegalArgumentException("fetch-model needs one Hugging Face repo id");
            }
            ModelFiles files = ModelFiles.hub(args.positional.get(0), args.get("revision", "main"), ModelFiles.defaultCacheRoot());
            Path onnx = args.has("reranker") ? LocalReranker.prefetch(files) : LocalEmbedder.prefetch(files, args.get("onnx-file", ""));
            System.out.println("Cached " + files.describe() + " (" + onnx.getFileName() + ") under " + ModelFiles.defaultCacheRoot());
            return;
        }
        String configPath = args.get("config", System.getenv().getOrDefault("APPLICATION_CONF_LOCATION", "keyvector.conf"));
        if (!new File(configPath).exists()) {
            System.err.println("No config file at " + configPath + " (see keyvector.example.conf)");
            System.exit(2);
        }
        KeyspacesConfig config = new KeyspacesConfig(configPath);
        Settings settings = Settings.from(config.getConfig());
        // check reads the next block itself, so a mistake there is reported as a failed check.
        Settings next = "check".equals(args.command) ? null : Settings.next(config.getConfig());
        if (args.has("next") && next == null) {
            throw new IllegalArgumentException("--next needs a keyvector.next block naming the new model and index");
        }
        // The index a command reads and writes: --next picks the one a migration is moving to.
        Settings target = args.has("next") ? next : settings;

        switch (args.command) {
            case "run":
                run(config);
                break;
            case "backfill":
                withEngine(config, target, null, (rows, engine, sink, embedder) -> {
                    SyncEngine.Result r = new Backfill(rows, engine, sink).run(new Backfill.Options(
                        args.getInt("page-size", 500), args.getInt("batch-size", 100),
                        args.getLong("limit", 0), args.has("skip-existing")));
                    System.out.println(Json.write(summary(r)));
                });
                break;
            case "resync":
                if (args.positional.isEmpty()) {
                    throw new IllegalArgumentException("resync needs at least one key");
                }
                withEngine(config, settings, next, (rows, engine, sink, embedder) ->
                    System.out.println(Json.write(summary(new Resync(rows, engine).keys(args.positional)))));
                break;
            case "redrive":
                withEngine(config, settings, next, (rows, engine, sink, embedder) -> {
                    String queue = args.get("queue-url", KeyspacesConfig.getConfigValue(config.getConfig(),
                        "keyvector.processor.dead-letter-queue-url", "", false));
                    System.out.println(Json.write(summary(new Redrive(new Resync(rows, engine), queue, settings.requireRegion("the dead-letter queue")).drain())));
                });
                break;
            case "verify":
                if (!verify(config, target, args)) {
                    System.exit(1);
                }
                break;
            case "query":
                query(config, target, args);
                break;
            case "create-table":
                createTable(config, target);
                break;
            case "check":
                System.exit(Check.run(config, settings) ? 0 : 1);
                break;
            default:
                System.err.println("Unknown command: " + args.command + "\n\n" + USAGE);
                System.exit(2);
        }
        System.exit(0);
    }

    interface EngineTask {
        void accept(KeyspacesRows rows, SyncEngine engine, VectorSink sink, Embedder embedder) throws Exception;
    }

    /**
     * Runs {@code task} against {@code settings}' index. With {@code alsoNext}, the engine also
     * writes every change to that index (a model migration's); {@code sink} and {@code embedder}
     * stay the first index's.
     */
    private static void withEngine(KeyspacesConfig config, Settings settings, Settings alsoNext, EngineTask task) throws Exception {
        try (Embedder embedder = Embedders.create(settings); VectorSink sink = Sinks.create(settings, config::getOrCreateCqlSession);
             Embedder nextEmbedder = alsoNext == null ? null : Embedders.create(alsoNext);
             VectorSink nextSink = alsoNext == null ? null : Sinks.create(alsoNext, config::getOrCreateCqlSession)) {
            CqlSession session = config.getOrCreateCqlSession();
            try {
                KeyspacesRows rows = new KeyspacesRows(session, settings.keyspace(), settings.table());
                SyncEngine engine = new SyncEngine(settings.planner(), embedder, sink, settings.chunker());
                if (alsoNext != null) {
                    engine = engine.alsoWriting(new SyncEngine(alsoNext.planner(), nextEmbedder, nextSink, alsoNext.chunker()));
                }
                task.accept(rows, engine, sink, embedder);
            } finally {
                session.close();
            }
        }
    }

    /** @return true when the index matched, or every difference was fixed */
    private static boolean verify(KeyspacesConfig config, Settings settings, Args args) throws Exception {
        long sample = args.has("all") ? 0 : args.getLong("sample", 1000);
        boolean[] ok = {false};
        withEngine(config, settings, null, (rows, engine, sink, embedder) -> {
            Verify verify = new Verify(rows, settings.planner(), settings.chunker(), sink,
                args.has("vectors") ? embedder : null);
            Verify.Report report = verify.run(new Verify.Options(sample, sample, args.getInt("page-size", 500), args.has("vectors")));
            Map<String, Object> out = verifySummary(report);
            if (args.has("fix") && !report.clean()) {
                Verify.Fixed fixed = verify.fix(report, new Resync(rows, engine));
                Map<String, Object> f = summary(fixed.resynced());
                f.put("strays_deleted", fixed.straysDeleted());
                out.put("fixed", f);
                ok[0] = true;
            } else {
                ok[0] = report.clean();
            }
            System.out.println(Json.write(out));
        });
        return ok[0];
    }

    static final int EXAMPLES = 20;

    static Map<String, Object> verifySummary(Verify.Report r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("clean", r.clean());
        out.put("rows_checked", r.rowsChecked);
        out.put("keys_checked", r.keysChecked);
        out.put("rows_skipped", r.rowsSkipped);
        out.put("missing", r.missing.size());
        out.put("stale", r.stale.size());
        out.put("orphaned", r.orphaned.size());
        out.put("strays", r.strays.size());
        out.put("unreadable", r.unreadable.size());
        out.put("text_compared", r.textCompared);
        Map<String, Object> examples = new LinkedHashMap<>();
        putExamples(examples, "missing", r.missing);
        putExamples(examples, "stale", r.stale);
        putExamples(examples, "orphaned", r.orphaned);
        putExamples(examples, "strays", r.strays);
        putExamples(examples, "unreadable", r.unreadable);
        if (!examples.isEmpty()) {
            out.put("examples", examples);
        }
        return out;
    }

    private static void putExamples(Map<String, Object> out, String name, java.util.Collection<String> keys) {
        if (!keys.isEmpty()) {
            out.put(name, keys.stream().limit(EXAMPLES).toList());
        }
    }

    private static void query(KeyspacesConfig config, Settings settings, Args args) throws Exception {
        String text = String.join(" ", args.positional);
        if (text.isBlank()) {
            throw new IllegalArgumentException("query needs some text");
        }
        Map<String, Object> filter = args.has("filter") ? Json.readMap(args.get("filter", "{}")) : null;
        Reranker reranker = args.has("no-rerank") ? null : Embedders.reranker(settings);
        try (Embedder embedder = Embedders.create(settings); VectorSink sink = Sinks.create(settings, config::getOrCreateCqlSession)) {
            CqlSession session = args.has("no-rows") ? null : config.getOrCreateCqlSession();
            try {
                KeyspacesRows rows = session == null ? null : new KeyspacesRows(session, settings.keyspace(), settings.table());
                Planner planner = settings.planner();
                KeyvectorQuery q = new KeyvectorQuery(embedder, sink, rows == null ? null : rows::fetch,
                    planner.text(), settings.chunker(), planner.metadata().textKey(), reranker, settings.rerankCandidates());
                for (KeyvectorQuery.Result r : q.search(text, args.getInt("top-k", 10), filter)) {
                    Map<String, Object> line = new LinkedHashMap<>();
                    line.put("key", r.key());
                    if (r.chunk() != null) {
                        line.put("chunk", r.chunk());
                    }
                    line.put("distance", r.distance());
                    if (r.score() != null) {
                        line.put("score", r.score());
                    }
                    line.put("metadata", r.metadata());
                    if (r.row() != null) {
                        line.put("row", r.row());
                    }
                    System.out.println(Json.write(line));
                }
            } finally {
                config.close();
                if (reranker != null) {
                    reranker.close();
                }
            }
        }
    }

    /** Creates the Cassandra sink's table and indexes; running it again adds only what is missing. */
    private static void createTable(KeyspacesConfig config, Settings s) {
        if (!"cassandra".equals(s.sinkType())) {
            throw new IllegalArgumentException("create-table is for sink.type = cassandra; an S3 Vectors index is created"
                + " with the CloudFormation template or the console");
        }
        CqlSession session = config.getOrCreateCqlSession();
        try {
            for (String cql : CassandraSchema.statements(s)) {
                System.out.println(cql + ";");
                session.execute(com.datastax.oss.driver.api.core.cql.SimpleStatement.newInstance(cql)
                    .setTimeout(java.time.Duration.ofSeconds(60)));
            }
            session.checkSchemaAgreement();
            System.out.println("Created " + s.sinkKeyspace() + "." + s.sinkTable() + " with " + s.dimensions() + " dimensions.");
        } finally {
            config.close();
        }
    }

    private static Map<String, Object> summary(SyncEngine.Result r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("embedded", r.embedded());
        out.put("reused", r.reused());
        out.put("deleted", r.deleted());
        out.put("unchanged", r.unchanged());
        out.put("rejected", r.rejected());
        return out;
    }

    private static void run(KeyspacesConfig config) throws Exception {
        KCLScheduler kcl = new KCLScheduler(config);
        String workerId = AWSHelpers.createWorkerIdFromSTS();
        Scheduler scheduler = kcl.createScheduler(workerId);
        logger.info("Starting Keyvector worker {} for {}.{}", workerId, config.getKeyspaceName(), config.getTableName());
        CloudWatchPublisher metrics = startMetrics(config);
        CompletableFuture<Void> running = CompletableFuture.runAsync(scheduler::run);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            // Ask KCL to stop and checkpoint; processors mid-retry stop without checkpointing.
            // Bounded: while KCL is still starting (it waits for its lease table's index,
            // which can take minutes) a graceful shutdown never completes, and an unbounded
            // wait left the process unkillable except by SIGKILL. Nothing is lost by giving
            // up: an unacknowledged batch is simply read again by the next worker.
            try {
                scheduler.startGracefulShutdown().get(SHUTDOWN_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                logger.warn("Graceful shutdown did not finish within {}s ({}); stopping anyway",
                    SHUTDOWN_TIMEOUT_SECONDS, e.toString());
                scheduler.shutdown();
            }
            if (metrics != null) {
                metrics.close();
            }
        }));
        try {
            HealthServer.start();
        } catch (Exception e) {
            // A health endpoint that cannot bind must not take the worker down with it.
            logger.error("Health endpoint did not start ({}); the worker keeps running", e.toString());
        }
        running.join();
    }

    /** Null when metrics are switched off or the publisher cannot start; the worker runs either way. */
    private static CloudWatchPublisher startMetrics(KeyspacesConfig config) {
        if (!config.getConfigValue("keyvector.metrics.enabled", true, false)) {
            logger.info("Metrics are switched off (metrics.enabled = false)");
            return null;
        }
        try {
            CloudWatchPublisher p = new CloudWatchPublisher(SyncMetrics.get(),
                config.getConfigValue("keyvector.metrics.namespace", "Keyvector", false),
                config.getKeyspaceName(), config.getTableName(), config.getRegion());
            p.start(60);
            return p;
        } catch (Exception e) {
            logger.error("Metrics did not start ({}); the worker keeps running", e.toString());
            return null;
        }
    }

    /** --name value, --flag, and positional arguments. */
    static final class Args {
        String command;
        final Map<String, String> options = new LinkedHashMap<>();
        final List<String> positional = new ArrayList<>();

        static Args parse(String[] argv) {
            Args a = new Args();
            for (int i = 0; i < argv.length; i++) {
                String s = argv[i];
                if (s.startsWith("--")) {
                    String name = s.substring(2);
                    int eq = name.indexOf('=');
                    if (eq >= 0) {
                        a.options.put(name.substring(0, eq), name.substring(eq + 1));
                    } else if (i + 1 < argv.length && !argv[i + 1].startsWith("--") && takesValue(name)) {
                        a.options.put(name, argv[++i]);
                    } else {
                        a.options.put(name, "true");
                    }
                } else if (a.command == null) {
                    a.command = s;
                } else {
                    a.positional.add(s);
                }
            }
            return a;
        }

        private static boolean takesValue(String name) {
            return List.of("config", "page-size", "batch-size", "limit", "queue-url", "top-k", "filter", "revision", "onnx-file", "sample").contains(name);
        }

        boolean has(String name) {
            return options.containsKey(name);
        }

        String get(String name, String def) {
            return options.getOrDefault(name, def);
        }

        int getInt(String name, int def) {
            return has(name) ? Integer.parseInt(options.get(name)) : def;
        }

        long getLong(String name, long def) {
            return has(name) ? Long.parseLong(options.get(name)) : def;
        }
    }
}
