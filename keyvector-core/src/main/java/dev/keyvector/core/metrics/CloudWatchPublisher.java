package dev.keyvector.core.metrics;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;
import software.amazon.awssdk.services.cloudwatch.model.PutMetricDataRequest;
import software.amazon.awssdk.services.cloudwatch.model.StandardUnit;

/**
 * Publishes {@link SyncMetrics} to CloudWatch once a minute, under one namespace with the
 * keyspace and table as dimensions.
 *
 * <p>Every counter is published every minute, zeros included, so a sum over a period is a
 * real zero rather than missing data. A failed publish is logged and the minute is lost: the
 * worker's job is the index, and a metrics outage must never slow or stop it.
 */
public final class CloudWatchPublisher implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(CloudWatchPublisher.class);

    private final SyncMetrics metrics;
    private final String namespace;
    private final List<Dimension> dimensions;
    private final CloudWatchClient client;
    private final ScheduledExecutorService timer;

    public CloudWatchPublisher(SyncMetrics metrics, String namespace, String keyspace, String table, String region) {
        this.metrics = metrics;
        this.namespace = namespace;
        this.dimensions = List.of(
            Dimension.builder().name("Keyspace").value(keyspace).build(),
            Dimension.builder().name("Table").value(table).build());
        this.client = CloudWatchClient.builder().region(Region.of(region)).build();
        this.timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "keyvector-metrics");
            t.setDaemon(true);
            return t;
        });
    }

    public void start(long periodSeconds) {
        timer.scheduleAtFixedRate(this::publishSafely, periodSeconds, periodSeconds, TimeUnit.SECONDS);
        logger.info("Publishing metrics to CloudWatch namespace {} every {}s", namespace, periodSeconds);
    }

    private void publishSafely() {
        try {
            publish();
        } catch (Exception e) {
            logger.warn("Could not publish metrics to CloudWatch ({}); this minute is lost", e.toString());
        }
    }

    void publish() {
        client.putMetricData(PutMetricDataRequest.builder()
            .namespace(namespace)
            .metricData(data(metrics.snapshot(), dimensions, Instant.now()))
            .build());
    }

    static List<MetricDatum> data(Map<String, Long> values, List<Dimension> dimensions, Instant at) {
        List<MetricDatum> out = new ArrayList<>(values.size());
        values.forEach((name, value) -> out.add(MetricDatum.builder()
            .metricName(name)
            .dimensions(dimensions)
            .timestamp(at)
            .value((double) value)
            .unit(SyncMetrics.LAG.equals(name) ? StandardUnit.SECONDS : StandardUnit.COUNT)
            .build()));
        return out;
    }

    @Override
    public void close() {
        timer.shutdown();
        // One last publish, so a deployment does not lose the minute it stopped in.
        publishSafely();
        client.close();
    }
}
