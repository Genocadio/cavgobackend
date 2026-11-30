package com.gocavgo.delivary.config.nexid;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.EdECPrivateKeySpec;
import java.security.spec.NamedParameterSpec;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Minimal RFC 9421 signer matching NexID's {@code internal/requestsig} format.
 *
 * <p>The signature covers @method, @target-uri, Content-Digest, Authorization,
 * X-Idempotency-Key, X-Request-Context, plus created, nonce, alg and keyid
 * signature parameters. It is deliberately narrow: one label ({@code nexid}),
 * one algorithm (Ed25519), no custom fields.
 */
@Component
public final class Rfc9421Signer {

    private static final String LABEL = "nexid";
    private static final String CONTEXT_HEADER = "x-request-context";
    private static final String CONTEXT_VALUE = "request-v1";
    private static final String COVERED_COMPONENTS =
            "(\"@method\" \"@target-uri\" \"content-digest\" \"authorization\" " +
            "\"x-idempotency-key\" \"x-request-context\")";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final NexIdProperties properties;
    private final PrivateKey privateKey;
    private final String keyId;

    public Rfc9421Signer(NexIdProperties properties) {
        this.properties = properties;
        PrivateKey loadedKey = null;
        String loadedKid = properties.requestKeyKid;
        try {
            String encoded = properties.requestKeyPrivate;
            if (encoded.isBlank() && !properties.requestKeyFile.isBlank()) {
                JsonNode file = MAPPER.readTree(Files.readString(Path.of(properties.requestKeyFile)));
                encoded = file.path("private_key").asText("");
                if (loadedKid.isBlank()) loadedKid = file.path("kid").asText("");
            }
            if (!encoded.isBlank()) {
                loadedKey = privateKeyFromBase64Url(encoded);
            }
        } catch (Exception e) {
            throw new IllegalStateException("NexID request key could not be loaded", e);
        }
        this.privateKey = loadedKey;
        this.keyId = loadedKid == null ? "" : loadedKid.trim();
    }

    public boolean isConfigured() {
        return privateKey != null && !keyId.isBlank();
    }

    /** Returns the signed header map to add to the outgoing request. */
    public Map<String, String> sign(String method, URI uri, byte[] body,
                                    String authorization, String idempotencyKey) {
        if (!isConfigured()) {
            throw new IllegalStateException("NexID request signing is not configured");
        }
        if (authorization == null || authorization.isBlank()
                || idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Authorization and idempotency key are required");
        }
        if (uri.getFragment() != null) {
            throw new IllegalArgumentException("Signed NexID URIs must not contain a fragment");
        }

        byte[] safeBody = body == null ? new byte[0] : body;
        String created = String.valueOf(Instant.now().getEpochSecond());
        byte[] nonceBytes = new byte[16];
        RANDOM.nextBytes(nonceBytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);

        Map<String, String> values = new LinkedHashMap<>();
        values.put("@method", method.toUpperCase(Locale.ROOT));
        values.put("@target-uri", uri.toString());
        values.put("content-digest", "sha-256=:" + base64(sha256(safeBody)) + ":");
        values.put("authorization", authorization);
        values.put("x-idempotency-key", idempotencyKey);
        values.put(CONTEXT_HEADER, CONTEXT_VALUE);

        String params = signatureParams(created, nonce);
        String signatureBase = buildSignatureBase(values, params);

        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(privateKey);
            signer.update(signatureBase.getBytes(StandardCharsets.UTF_8));
            String signatureHeader = LABEL + "=:" + base64(signer.sign()) + ":";

            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Type", "application/json");
            headers.put("Authorization", authorization);
            headers.put("X-Idempotency-Key", idempotencyKey);
            headers.put("X-Request-Context", CONTEXT_VALUE);
            headers.put("Content-Digest", values.get("content-digest"));
            headers.put("Signature-Input", LABEL + "=" + params);
            headers.put("Signature", signatureHeader);
            return headers;
        } catch (Exception e) {
            throw new IllegalStateException("NexID request signing failed", e);
        }
    }

    static String buildSignatureBase(Map<String, String> values, String signatureParams) {
        StringBuilder base = new StringBuilder();
        base.append("\"@method\": ").append(values.get("@method")).append('\n');
        base.append("\"@target-uri\": ").append(values.get("@target-uri")).append('\n');
        base.append("\"content-digest\": ").append(values.get("content-digest")).append('\n');
        base.append("\"authorization\": ").append(values.get("authorization")).append('\n');
        base.append("\"x-idempotency-key\": ").append(values.get("x-idempotency-key")).append('\n');
        base.append("\"x-request-context\": ").append(values.get(CONTEXT_HEADER)).append('\n');
        base.append("\"@signature-params\": ").append(signatureParams);
        return base.toString();
    }

    private String signatureParams(String created, String nonce) {
        return COVERED_COMPONENTS
                + ";created=" + created
                + ";nonce=\"" + escape(nonce) + "\""
                + ";alg=\"ed25519\""
                + ";keyid=\"" + escape(keyId) + "\"";
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static PrivateKey privateKeyFromBase64Url(String value) throws Exception {
        byte[] raw = decodeBase64Url(value);
        if (raw.length == 64) {
            raw = Arrays.copyOfRange(raw, 0, 32);
        }
        if (raw.length != 32) {
            throw new IllegalArgumentException("request key must be 32 or 64 bytes");
        }
        return KeyFactory.getInstance("Ed25519")
                .generatePrivate(new EdECPrivateKeySpec(NamedParameterSpec.ED25519, raw));
    }

    private static byte[] decodeBase64Url(String value) {
        String padded = value;
        int remainder = padded.length() % 4;
        if (remainder != 0) {
            padded += "=".repeat(4 - remainder);
        }
        return Base64.getUrlDecoder().decode(padded);
    }

    private static byte[] sha256(byte[] value) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(value);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String base64(byte[] value) {
        return Base64.getEncoder().encodeToString(value);
    }
}
