package com.nexxserve.cavgomqt.outbox;

import com.nexxserve.cavgomqt.entity.OutboxEventEntity;

/**
 * Testable boundary around the mail transport. Results map directly to relay
 * state transitions: ACK -> SENT, all others -> retry/backoff.
 */
public interface OutboxPublisher {

    enum Result {
        ACK,
        NACK,
        RETURNED,
        ERROR
    }

    Result send(OutboxEventEntity event);
}
