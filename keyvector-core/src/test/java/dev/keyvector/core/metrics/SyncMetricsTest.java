package dev.keyvector.core.metrics;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;
import software.amazon.awssdk.services.cloudwatch.model.StandardUnit;

class SyncMetricsTest {

    private static final Instant NOW = Instant.parse("2026-11-30T12:00:00Z");
    private final SyncMetrics m = new SyncMetrics(Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void countersAreReportedThenReset() {
        m.add(SyncMetrics.EMBEDDED, 3);
        m.add(SyncMetrics.EMBEDDED, 2);
        m.add(SyncMetrics.DEAD_LETTERED, 1);
        Map<String, Long> first = m.snapshot();
        assertEquals(5L, first.get(SyncMetrics.EMBEDDED));
        assertEquals(1L, first.get(SyncMetrics.DEAD_LETTERED));
        assertEquals(0L, first.get(SyncMetrics.DELETED), "every counter is reported, zeros included");
        assertEquals(0L, m.snapshot().get(SyncMetrics.EMBEDDED));
    }

    @Test
    void anIdleWorkerReportsNoLagRatherThanZero() {
        assertFalse(m.snapshot().containsKey(SyncMetrics.LAG));
    }

    @Test
    void lagIsTheNewestAppliedChangesAge() {
        m.batchStarted("s1", NOW.minusSeconds(10));
        m.batchFinished("s1", NOW.minusSeconds(4));
        assertEquals(4L, m.snapshot().get(SyncMetrics.LAG));
        assertFalse(m.snapshot().containsKey(SyncMetrics.LAG), "reset after the snapshot");
    }

    @Test
    void aStuckBatchKeepsReportingItsAge() {
        m.batchStarted("s1", NOW.minusSeconds(600));
        m.batchStarted("s2", NOW.minusSeconds(5));
        m.batchFinished("s2", NOW.minusSeconds(1));
        assertEquals(600L, m.snapshot().get(SyncMetrics.LAG));
        assertEquals(600L, m.snapshot().get(SyncMetrics.LAG), "still stuck, still reported");
    }

    @Test
    void aReleasedShardNoLongerCounts() {
        m.batchStarted("s1", NOW.minusSeconds(600));
        m.shardReleased("s1");
        assertFalse(m.snapshot().containsKey(SyncMetrics.LAG));
    }

    @Test
    void lagIsPublishedInSecondsAndCountsAsCounts() {
        List<MetricDatum> data = CloudWatchPublisher.data(Map.of(SyncMetrics.LAG, 5L, SyncMetrics.EMBEDDED, 2L), List.of(), NOW);
        for (MetricDatum d : data) {
            assertEquals(SyncMetrics.LAG.equals(d.metricName()) ? StandardUnit.SECONDS : StandardUnit.COUNT, d.unit());
        }
    }
}
