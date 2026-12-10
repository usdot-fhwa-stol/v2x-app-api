package com.neaera.cvmec.kafkaproducer.tasks;

import com.neaera.cvmec.kafkaproducer.config.RetainProperties;
import com.neaera.cvmec.kafkaproducer.services.GeohashCacheService;
import com.neaera.cvmec.kafkaproducer.models.GeoHashRoutedMsg;
import com.neaera.cvmec.kafkaproducer.services.KafkaProducerService;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class PublishGeoMessagesTask {
    private final GeohashCacheService geohashCacheService;
    private final KafkaProducerService kafkaProducerService;
    private final RetainProperties retainProperties;
    private final Clock clock;
    private final ExecutorService messagePublishingExecutor;

    /**
     * @param geohashCacheService  the cached messages
     * @param kafkaProducerService sends them to Kafka
     * @param retainProperties     the refresh interval for retained messages
     * @param clock                the clock for expiry and refresh checks
     */
    @Autowired
    public PublishGeoMessagesTask(GeohashCacheService geohashCacheService, KafkaProducerService kafkaProducerService,
            RetainProperties retainProperties, Clock clock) {
        this.geohashCacheService = geohashCacheService;
        this.kafkaProducerService = kafkaProducerService;
        this.retainProperties = retainProperties;
        this.clock = clock;
        // Create a thread pool with optimal size for message publishing
        this.messagePublishingExecutor = Executors.newFixedThreadPool(
                Math.min(Runtime.getRuntime().availableProcessors() * 2, 20));
    }

    /**
     * Shutdown the executor service gracefully when the application stops
     */
    @PreDestroy
    public void shutdown() {
        if (messagePublishingExecutor != null && !messagePublishingExecutor.isShutdown()) {
            log.debug("Shutting down message publishing executor");
            messagePublishingExecutor.shutdown();
            try {
                if (!messagePublishingExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                    log.warn("Executor did not terminate gracefully, forcing shutdown");
                    messagePublishingExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                log.error("Interrupted while waiting for executor termination", e);
                messagePublishingExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Runs at 1 Hz. In order:
     * <ol>
     * <li>drops cached messages whose deployment has reached its end time
     * (their MQTT expiry removes them from the broker);</li>
     * <li>sends a clear for each retained message that was removed, before
     * any new message for the same geohash;</li>
     * <li>sends every message that isn't retained, and each retained message
     * that is new, changed, or not sent for the refresh interval.</li>
     * </ol>
     * A retained message is marked sent only once Kafka acknowledges it, so a
     * failed send is retried on the next tick; a failed clear is queued again,
     * and once it is sent the geohash's retained messages are sent again after
     * it, since it went out after them.
     */
    @Scheduled(fixedRateString = "1000") // Runs every second (1Hz)
    public void publishCachedMessages() {
        log.debug("Publishing cached geohash messages to Kafka");

        try {
            geohashCacheService.evictExpired(clock.instant());

            List<CompletableFuture<?>> publishingTasks = new ArrayList<>();
            for (GeoHashRoutedMsg removed : geohashCacheService.drainPendingRetainedClears()) {
                publishingTasks.add(kafkaProducerService.sendRetainedClear(removed)
                        .whenComplete((result, error) -> {
                            if (error == null) {
                                geohashCacheService.retainedClearSent(removed);
                            } else {
                                geohashCacheService.requeueRetainedClear(removed);
                            }
                        }));
            }

            List<GeoHashRoutedMsg> dueMessages = geohashCacheService.messagesDue(clock.instant(),
                    retainProperties.getRefreshInterval());

            // Publish messages in parallel
            for (GeoHashRoutedMsg message : dueMessages) {
                publishingTasks.add(CompletableFuture
                        .supplyAsync(() -> kafkaProducerService.sendGeoHashRoutedMsgAsProtobuf(message),
                                messagePublishingExecutor)
                        .thenCompose(sent -> sent)
                        .whenComplete((result, error) -> {
                            if (error == null) {
                                geohashCacheService.markSent(message, clock.instant());
                            } else {
                                log.error("Failed to publish message for geohash {}", message.getGeohash(), error);
                            }
                        }));
            }

            if (publishingTasks.isEmpty()) {
                log.debug("No cached messages due");
                return;
            }

            // Wait for all tasks, with a timeout to avoid blocking indefinitely.
            // A failed send fails allOf, but each one is handled above.
            try {
                CompletableFuture.allOf(publishingTasks.toArray(new CompletableFuture[0])).get(5, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                log.debug("Some messages failed to send and will be retried", e);
            }

            log.debug("Published {} geohash messages", dueMessages.size());
        } catch (java.util.concurrent.TimeoutException e) {
            log.warn("Publishing timed out after 5 seconds. Some messages may still be processing.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("Error occurred while publishing cached geohash messages", e);
        }
    }
}
