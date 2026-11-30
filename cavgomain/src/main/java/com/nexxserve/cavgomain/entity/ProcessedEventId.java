package com.nexxserve.cavgomain.entity;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/** Composite key for the durable consumer idempotency ledger. */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ProcessedEventId implements Serializable {

    private String consumerName;
    private String eventId;
}
