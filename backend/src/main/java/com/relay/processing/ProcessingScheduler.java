package com.relay.processing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Enables Spring scheduling for the application (this poller and the session sweeper) and polls
 * for due processing jobs. Set {@code relay.scheduling.enabled=false} to turn every scheduled task
 * off, which tests use to drive {@link ProcessingService#runDueJobs()} deterministically.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "relay.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class ProcessingScheduler {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessingScheduler.class);

    private final ProcessingService processing;

    public ProcessingScheduler(ProcessingService processing) {
        this.processing = processing;
    }

    @Scheduled(fixedDelayString = "${relay.processing.poll-interval-ms:500}",
            initialDelayString = "${relay.processing.poll-interval-ms:500}")
    public void poll() {
        try {
            processing.runDueJobs();
        } catch (RuntimeException e) {
            LOG.warn("Processing poll failed: {}", e.toString());
        }
    }
}
