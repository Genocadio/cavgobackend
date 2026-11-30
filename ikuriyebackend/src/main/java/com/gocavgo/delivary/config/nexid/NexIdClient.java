package com.gocavgo.delivary.config.nexid;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.gocavgo.delivary.dto.nexid.NexIdChallenge;
import com.gocavgo.delivary.dto.nexid.NexIdException;
import com.gocavgo.delivary.dto.nexid.NexIdLifecycleResult;
import com.gocavgo.delivary.dto.nexid.NexIdVerifyResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Backend-only NexID HTTP client. Credentials, JWTs, refs, receipts and
 * signatures never leave this class and are never logged.
 */
@Component
public final class NexIdClient {

    private static final Logger log = LoggerFactory.getLogger(NexIdClient.class);

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final NexIdProperties properties;
    private final Rfc9421Signer signer;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public NexIdClient(NexIdProperties properties, Rfc9421Signer signer) {
        this.properties = properties;
        this.signer = signer;
    }

    public boolean isEnabled() {
        return properties.isApiConfigured();
    }

    public NexIdVerifyResponse verify(String credential, String intent, String deviceHash) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("credential", credential);
        body.put("audience", properties.audience);
        body.put("mode", "LIVE");
        body.put("intent", intent);
        if (deviceHash != null) body.put("device_id", deviceHash);
        return post("/v1/credentials/verify", body, false, null, NexIdVerifyResponse.class);
    }

    /** Manual verification is signed even though it is read-only. */
    public NexIdVerifyResponse verifyManual(String code, String intent, String deviceHash,
                                            String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("audience", properties.audience);
        body.put("mode", "LIVE");
        body.put("intent", intent);
        if (deviceHash != null) body.put("device_id", deviceHash);
        return post("/v1/verify/manual", body, true, idempotencyKey, NexIdVerifyResponse.class);
    }

    public NexIdLifecycleResult activate(String ref, String receipt, String idempotencyKey) {
        Map<String, Object> body = lifecycleBody(ref, receipt, null, idempotencyKey);
        return post("/v1/credentials/activate", body, true, idempotencyKey, NexIdLifecycleResult.class);
    }

    public NexIdLifecycleResult consume(String ref, String receipt, String idempotencyKey) {
        Map<String, Object> body = lifecycleBody(ref, receipt, null, idempotencyKey);
        return post("/v1/credentials/consume", body, true, idempotencyKey, NexIdLifecycleResult.class);
    }

    public NexIdLifecycleResult suspend(String ref, String idempotencyKey) {
        Map<String, Object> body = lifecycleBody(ref, null, null, idempotencyKey);
        return post("/v1/credentials/suspend", body, true, idempotencyKey, NexIdLifecycleResult.class);
    }

    public NexIdChallenge challenge(String purpose, String resourceId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("purpose", purpose);
        if (resourceId != null) body.put("resource_id", resourceId);
        return post("/v1/challenges", body, false, null, NexIdChallenge.class);
    }

    public NexIdLifecycleResult revoke(String ref, String challenge, String idempotencyKey) {
        Map<String, Object> body = lifecycleBody(ref, null, challenge, idempotencyKey);
        return post("/v1/credentials/revoke", body, true, idempotencyKey, NexIdLifecycleResult.class);
    }

    public NexIdLifecycleResult status(String ref) {
        String encoded = URLEncoder.encode(ref, StandardCharsets.UTF_8);
        return send("GET", "/v1/credentials/status?ref=" + encoded,
                new byte[0], false, null, NexIdLifecycleResult.class);
    }

    private Map<String, Object> lifecycleBody(String ref, String receipt,
                                              String challenge, String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ref", ref);
        if (receipt != null) body.put("receipt", receipt);
        if (challenge != null) body.put("challenge", challenge);
        body.put("idempotency_key", idempotencyKey);
        return body;
    }

    private <T> T post(String path, Object body, boolean signed,
                       String idempotencyKey, Class<T> responseType) {
        byte[] bytes;
        try {
            bytes = MAPPER.writeValueAsBytes(body);
        } catch (Exception e) {
            throw new IllegalStateException("Could not serialize NexID request", e);
        }
        return send("POST", path, bytes, signed, idempotencyKey, responseType);
    }

    private <T> T send(String method, String path, byte[] body, boolean signed,
                       String idempotencyKey, Class<T> responseType) {
        if (!isEnabled()) {
            throw new IllegalStateException("NexID client is not configured");
        }
        String authorization = "Bearer " + bearerToken();
        URI uri = URI.create(properties.baseUrl + path);

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json");

        if (signed) {
            if (!signer.isConfigured()) {
                throw new IllegalStateException("NexID request signing is not configured");
            }
            signer.sign(method, uri, body, authorization, idempotencyKey)
                    .forEach(builder::header);
            builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        } else {
            builder.header("Authorization", authorization);
            if ("POST".equals(method)) {
                builder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            } else {
                builder.GET();
            }
        }

        try {
            HttpResponse<String> response = httpClient.send(
                    builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String code = safeErrorCode(response.body());
                log.warn("NexID request failed: path={}, status={}, error={}",
                        safePath(path), response.statusCode(), code);
                throw new NexIdException(response.statusCode(), code,
                        "NexID request failed with status " + response.statusCode());
            }
            if (response.body() == null || response.body().isBlank()) {
                throw new NexIdException(response.statusCode(), "empty_response",
                        "NexID returned an empty response");
            }
            return MAPPER.readValue(response.body(), responseType);
        } catch (NexIdException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NexIdException(0, "interrupted", "NexID request interrupted");
        } catch (Exception e) {
            log.warn("NexID transport error: path={}, type={}", safePath(path), e.getClass().getSimpleName());
            throw new NexIdException(0, "transport_error", "NexID request failed");
        }
    }

    private String bearerToken() {
        if (!properties.jwt.isBlank()) {
            return properties.jwt;
        }
        try {
            return Files.readString(Path.of(properties.tokenFile)).trim();
        } catch (Exception e) {
            throw new IllegalStateException("NexID token file could not be read");
        }
    }

    /** Strips query strings because status URLs carry the protected NexID ref. */
    private static String safePath(String path) {
        int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }

    /** Extracts only a stable machine code. Never logs or returns response bodies. */
    private static String safeErrorCode(String body) {
        if (body == null || body.isBlank()) return "unknown";
        try {
            JsonNode node = MAPPER.readTree(body);
            String code = node.path("error").path("code").asText("");
            if (code.isBlank()) code = node.path("code").asText("");
            if (code.isBlank()) code = node.path("reason").asText("");
            return code.isBlank() ? "unknown" : code;
        } catch (Exception e) {
            return "unparseable_error";
        }
    }
}
