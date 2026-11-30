package com.gocavgo.Navigation.service;

import com.gocavgo.Navigation.model.OutboxEvent;

/** Minimal broker boundary for the outbox relay: one send, one terminal-ish result. */
public interface OutboxPublisher {

    enum Result {
        ACK,
        NACK,
        RETURNED,
        ERROR
    }

    Result publish(OutboxEvent event);
}
