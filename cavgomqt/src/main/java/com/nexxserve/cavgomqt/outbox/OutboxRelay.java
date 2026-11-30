package com.nexxserve.cavgomqt.outbox;

import com.nexxserve.cavgomqt.entity.OutboxEventEntity;
import com.nexxserve.cavgomqt.entity.OutboxStatus;
import com.nexxserve.cavgomqt.repository.OutboxEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;

/** Claims a bounded set of durable rows, publishes them and persists the outcome. */
@Component
public class OutboxRelay {

    private static final Logger logger = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxEventRepository repository;
    private final OutboxPublisher publisher;

    @Value("${outbox.relay.batch-size:100}")
    private int batchSize = 100;

    @Value("${outbox.relay.max-attempts:5}")
    private int maxAttempts = 5;

    @Value("${outbox.relay.retry-backoff-ms:1000}")
    private long retryBackoffMs = 1_000L;

    @Value("${outbox.relay.claim-lease-ms:30000}")
    private long claimLeaseMs = 30_000L;

    public OutboxRelay(OutboxEventRepository repository, OutboxPublisher publisher) {
        this.repository = repository;
        this.publisher = publisher;
    }

    @Scheduled(fixedDelayString = "${outbox.relay.interval-ms:1000}")
    public void relayOnce() {
        PageRequest page = PageRequest.of(0, Math.max(1, batchSize),
                Sort.by("nextAttemptAt").and(Sort.by("id")));
        List<OutboxEventEntity> rows = repository.findClaimable(page);
        if (rows == null || rows.isEmpty()) {
            return;
        }

        for (OutboxEventEntity row : rows) {
            if (row == null || row.getStatus() != OutboxStatus.PENDING) {
                continue;
            }
            relayRow(row);
        }
    }

    private void relayRow(OutboxEventEntity row) {
        if (row.getAttempts() >= maxAttempts) {
            markFailed(row, "max attempts exhausted before publish");
            repository.save(row);
            return;
        }

        // Move nextAttemptAt into the future before sending. The @Version bump
        // makes this a DB claim: a second relay instance loses the optimistic
        // lock and skips the row instead of sending a duplicate.
        LocalDateTime now = LocalDateTime.now();
        row.setAttempts(row.getAttempts() + 1);
        row.setNextAttemptAt(now.plus(claimLeaseMs, ChronoUnit.MILLIS));
        try {
            repository.saveAndFlush(row);
        } catch (OptimisticLockingFailureException e) {
            logger.debug("Outbox row {} claimed by another instance; skipping", row.getId());
            return;
        }

        OutboxPublisher.Result result;
        String error = null;
        try {
            result = publisher.send(row);
        } catch (Exception e) {
            result = OutboxPublisher.Result.ERROR;
            error = e.getMessage();
        }
        if (result == null) {
            result = OutboxPublisher.Result.ERROR;
        }

        if (result == OutboxPublisher.Result.ACK) {
            row.setStatus(OutboxStatus.SENT);
            row.setSentAt(LocalDateTime.now());
            row.setLastError(null);
        } else {
            String reason = error != null ? error
                    : "broker " + result.name().toLowerCase(Locale.ROOT);
            row.setLastError(truncate(reason));
            if (row.getAttempts() >= maxAttempts) {
                markFailed(row, reason);
            } else {
                row.setStatus(OutboxStatus.PENDING);
                row.setNextAttemptAt(LocalDateTime.now().plus(
                        retryBackoffMs * (1L << Math.min(row.getAttempts() - 1, 10)),
                        ChronoUnit.MILLIS));
            }
        }
        repository.save(row);
    }

    private void markFailed(OutboxEventEntity row, String reason) {
        row.setStatus(OutboxStatus.FAILED);
        row.setLastError(truncate(reason));
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 2000 ? value : value.substring(0, 2000);
    }
}
