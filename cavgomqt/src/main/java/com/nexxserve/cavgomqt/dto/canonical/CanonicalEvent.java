package com.nexxserve.cavgomqt.dto.canonical;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Shared envelope for canonical CavGo integration events. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CanonicalEvent<T> {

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

    private T data;

    public CanonicalEvent() {
    }

    public CanonicalEvent(String eventId, String eventType, String schemaVersion,
            String occurredAt, String recordedAt, String sourceService,
            String correlationId, T data) {
        this.eventId = eventId;
        this.eventType = eventType;
        this.schemaVersion = schemaVersion;
        this.occurredAt = occurredAt;
        this.recordedAt = recordedAt;
        this.sourceService = sourceService;
        this.correlationId = correlationId;
        this.data = data;
    }

    public String getEventId() {
        return eventId;
    }

    public String getEventType() {
        return eventType;
    }

    public String getSchemaVersion() {
        return schemaVersion;
    }

    public String getOccurredAt() {
        return occurredAt;
    }

    public String getRecordedAt() {
        return recordedAt;
    }

    public String getSourceService() {
        return sourceService;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public T getData() {
        return data;
    }
}
