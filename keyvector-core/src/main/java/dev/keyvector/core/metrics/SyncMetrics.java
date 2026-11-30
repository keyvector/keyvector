package dev.keyvector.core.metrics;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What the worker counts while it runs, read and reset once a minute by the publisher.
 *
 * <p>One instance for the process ({@link #get()}). Until {@code keyvector run} starts a
 * publisher nothing reads it, so the one-off commands (backfill, resync, verify) count into
 * it harmlessly and publish nothing.
 *
 * <p><b>Lag</b> is the age of the oldest change not yet applied, or, when every shard is
 * caught up, the age the newest batch had when it was applied. Measuring the batch still in
 * flight is what makes a stalled shard visible: a shard retrying the same batch applies
 * nothing, so a lag measured only on success would stop reporting exactly when it matters.
 */
public final class SyncMetrics {

    /** Counter names, as published. */
    public static final String EMBEDDED = "RowsEmbedded";
    public static final String REUSED = "RowsReused";
    public static final String DELETED = "RowsDeleted";
    public static final String UNCHANGED = "RowsUnchanged";
    public static final String REJECTED = "RowsRejected";
    public static final String FAILED_ATTEMPTS = "BatchAttemptsFailed";
    public static final String DEAD_LETTERED = "RowsDeadLettered";
    public static final String LAG = "LagSeconds";

    static final String[] COUNTERS = {EMBEDDED, REUSED, DELETED, UNCHANGED, REJECTED, FAILED_ATTEMPTS, DEAD_LETTERED};

    // After COUNTERS: static fields initialize in order, and the constructor reads it.
    private static final SyncMetrics INSTANCE = new SyncMetrics(Clock.systemUTC());

    public static SyncMetrics get() {
        return INSTANCE;
    }

    private final Clock clock;
    private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
    /** Shard id to the creation time of the oldest change in its unapplied batch. */
    private final Map<String, Instant> inFlight = new ConcurrentHashMap<>();
    /** Highest lag of a batch applied since the last snapshot; -1 for none. */
    private final AtomicLong appliedLag = new AtomicLong(-1);

    SyncMetrics(Clock clock) {
        this.clock = clock;
        for (String c : COUNTERS) {
            counters.put(c, new AtomicLong());
        }
    }

    public void add(String counter, long n) {
        if (n != 0) {
            counters.computeIfAbsent(counter, k -> new AtomicLong()).addAndGet(n);
        }
    }

    /** A shard started (or is retrying) a batch whose oldest change was made at {@code oldest}. */
    public void batchStarted(String shard, Instant oldest) {
        if (shard != null && oldest != null) {
            inFlight.put(shard, oldest);
        }
    }

    /** The shard's batch was applied or parked; {@code newest} is its newest change. */
    public void batchFinished(String shard, Instant newest) {
        if (shard != null) {
            inFlight.remove(shard);
        }
        if (newest != null) {
            long lag = Math.max(0, clock.millis() - newest.toEpochMilli());
            appliedLag.accumulateAndGet(lag, Math::max);
        }
    }

    /** The shard is no longer ours (lease lost, shutdown): its batch is someone else's now. */
    public void shardReleased(String shard) {
        if (shard != null) {
            inFlight.remove(shard);
        }
    }

    /**
     * The counts since the last snapshot, reset to zero, and the lag ({@link #LAG}) if there
     * is one to report. Nothing applied and nothing in flight reports no lag rather than zero:
     * an idle table is not a caught-up table, and the alarm treats missing data as fine.
     */
    public Map<String, Long> snapshot() {
        Map<String, Long> out = new LinkedHashMap<>();
        for (String c : COUNTERS) {
            out.put(c, counters.get(c).getAndSet(0));
        }
        long lag = appliedLag.getAndSet(-1);
        long now = clock.millis();
        for (Instant oldest : inFlight.values()) {
            lag = Math.max(lag, Math.max(0, now - oldest.toEpochMilli()));
        }
        if (lag >= 0) {
            out.put(LAG, lag / 1000);
        }
        return out;
    }
}
