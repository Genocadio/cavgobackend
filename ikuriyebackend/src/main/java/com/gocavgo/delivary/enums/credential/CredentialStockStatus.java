package com.gocavgo.delivary.enums.credential;

/**
 * Lifecycle of a physical credential in Cavgo stock.
 *
 * <p>{@code CONSUMED} is terminal: NexID ONE_TIME credentials cannot be
 * reactivated, and the unique package index prevents a second binding.
 */
public enum CredentialStockStatus {
    AVAILABLE,
    BINDING,
    CONSUMED,
    QUARANTINE,
    VOID
}
