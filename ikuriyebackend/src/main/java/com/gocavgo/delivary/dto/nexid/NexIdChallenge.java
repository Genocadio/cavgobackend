package com.gocavgo.delivary.dto.nexid;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;

@JsonIgnoreProperties(ignoreUnknown = true)
public record NexIdChallenge(String challenge, Instant expiresAt) {
}
