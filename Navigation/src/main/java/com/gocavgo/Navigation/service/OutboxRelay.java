package com.gocavgo.Navigation.service;

import com.gocavgo.Navigation.model.OutboxEvent;
import com.gocavgo.Navigation.model.enums.OutboxStatus;
import com.gocavgo.Navigation.store.OutboxEventRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

@Component
@Slf4j
public class OutboxRelay {

    private final OutboxEventRepository repository;
    private final OutboxPublisher publisher;
    private final Clock clock;
    private final int batchSize;
    private final int maxAttempts;
    private final long backoffMs;

    public OutboxRelay(
            OutboxEventRepository repository,
            OutboxPublisher publisher,
            @Value("${navigation.outbox.batch-size:50}") int batchSize,
            @Value("${navigation.outbox.max-attempts:5}") int maxAttempts,
            @Value("${navigation.outbox.backoff-ms:1000}") long backoffMs) {
        this(repository, publisher, Clock.systemUTC(), batchSize, maxAttempts, backoffMs);
    }

    OutboxRelay(OutboxEventRepository repository, OutboxPublisher publisher, Clock clock,
            int batchSize, int maxAttempts, long backoffMs) {
        this.repository = repository;
        this.publisher = publisher;
        this.clock = clock;
        this.batchSize = batchSize;
        this.maxAttempts = maxAttempts;
        this.backoffMs = backoffMs;
    }

    @Scheduled(fixedDelayString = "${navigation.outbox.poll-ms:1000}")
    @Transactional
    public void relayOnce() {
        Instant now = clock.instant();
        List<OutboxEvent> batch = repository.findPendingBatch(now, batchSize);
        for (OutboxEvent event : batch) {
            // The query only returns PENDING rows; keep the guard for custom repositories.
            if (event.getStatus() != OutboxStatus.PENDING) {
                continue;
            }
            OutboxPublisher.Result result = publisher.publish(event);
            if (result == OutboxPublisher.Result.ACK) {
                event.setStatus(OutboxStatus.SENT);
                event.setSentAt(now);
                event.setLastError(null);
            } else {
                int attempts = event.getAttempts() + 1;
                event.setAttempts(attempts);
                event.setLastError(errorMessage(result));
                if (attempts >= maxAttempts) {
                    event.setStatus(OutboxStatus.FAILED);
                } else {
                    event.setStatus(OutboxStatus.PENDING);
                    event.setNextAttemptAt(now.plusMillis(backoffMs * (1L << Math.min(attempts - 1, 10))));
                }
            }
            repository.save(event);
        }
    }

    private static String errorMessage(OutboxPublisher.Result result) {
        return switch (result) {
            case NACK -> "Broker NACK";
            case RETURNED -> "Broker returned message (unroutable)";
            case ERROR -> "Publish error";
            case ACK -> throw new IllegalArgumentException("ACK is not a failure");
        };
    }
}
