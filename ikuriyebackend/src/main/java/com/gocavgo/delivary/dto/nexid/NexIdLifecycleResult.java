package com.gocavgo.delivary.dto.nexid;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record NexIdLifecycleResult(
        String status,
        String ref,
        String receipt,
        Integer version
) {
}
