package com.nexxserve.cavgomqt.entity;

/** Lifecycle of an outbox row. Only PENDING rows are eligible for relay. */
public enum OutboxStatus {
    PENDING,
    SENT,
    FAILED
}
