package com.nexxserve.cavgomain.dto.message;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Envelope for canonical CavGo events, specialized to the location fact. */
@Data
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CanonicalVehicleLocationEvent {

    @JsonProperty("event_id")
    private String eventId;

    @JsonProperty("event_type")
    private String eventType;

    @JsonProperty("schema_version")
    private String schemaVersion;

    @JsonProperty("occurred_at")
    private String occurredAt;

    @JsonProperty("recorded_at")
    private String recordedAt;

    @JsonProperty("source_service")
    private String sourceService;

    @JsonProperty("correlation_id")
    private String correlationId;

    private VehicleLocationObservedData data;
}
