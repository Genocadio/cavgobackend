package com.gocavgo.delivary.config.nexid;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.EdECPoint;
import java.security.spec.EdECPublicKeySpec;
import java.security.spec.NamedParameterSpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 8032 test-vector key. The signer must produce an RFC 9421 signature that
 * verifies against the public half with exactly the components NexID requires.
 */
class Rfc9421SignerTest {

    private static final String SEED_HEX =
            "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60";
    private static final String PUBLIC_HEX =
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a";
    private static final String KEY_ID = "test-key";
    private static final String BASE_URL = "https://id.nexxserve.dev";
    private static final String AUTHORIZATION = "Bearer test.jwt";
    private static final String IDEMPOTENCY_KEY = "idem-123";

    @Test
    void signsRequiredComponentsWithVerifiableSignature() throws Exception {
        byte[] body = "{\"ref\":\"ref_123\"}".getBytes(StandardCharsets.UTF_8);
        URI uri = URI.create(BASE_URL + "/v1/credentials/consume");

        Map<String, String> headers = signer().sign("POST", uri, body, AUTHORIZATION, IDEMPOTENCY_KEY);

        assertEquals("application/json", headers.get("Content-Type"));
        assertEquals(AUTHORIZATION, headers.get("Authorization"));
        assertEquals(IDEMPOTENCY_KEY, headers.get("X-Idempotency-Key"));
        assertEquals("request-v1", headers.get("X-Request-Context"));

        String expectedDigest = "sha-256=:" + Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(body)) + ":";
        assertEquals(expectedDigest, headers.get("Content-Digest"));

        String signatureInput = headers.get("Signature-Input");
        assertTrue(signatureInput.startsWith("nexid=("));
        assertTrue(signatureInput.contains(
                "\"@method\" \"@target-uri\" \"content-digest\" "
                        + "\"authorization\" \"x-idempotency-key\" \"x-request-context\""));
        assertTrue(signatureInput.contains(";created="));
        assertTrue(signatureInput.contains(";nonce=\""));
        assertTrue(signatureInput.contains(";alg=\"ed25519\""));
        assertTrue(signatureInput.contains(";keyid=\"" + KEY_ID + "\""));

        String signatureHeader = headers.get("Signature");
        assertTrue(signatureHeader.matches("nexid=:[A-Za-z0-9+/=]+:"));

        String params = signatureInput.substring("nexid=".length());
        String signatureBase = "\"@method\": POST\n"
                + "\"@target-uri\": " + uri + "\n"
                + "\"content-digest\": " + headers.get("Content-Digest") + "\n"
                + "\"authorization\": " + AUTHORIZATION + "\n"
                + "\"x-idempotency-key\": " + IDEMPOTENCY_KEY + "\n"
                + "\"x-request-context\": request-v1\n"
                + "\"@signature-params\": " + params;

        byte[] signature = Base64.getDecoder().decode(
                signatureHeader.substring("nexid=:".length(), signatureHeader.length() - 1));
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(publicKey());
        verifier.update(signatureBase.getBytes(StandardCharsets.UTF_8));
        assertTrue(verifier.verify(signature), "signature must verify over the RFC 9421 base");
    }

    private static Rfc9421Signer signer() {
        String privateKey = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(HexFormat.of().parseHex(SEED_HEX + PUBLIC_HEX));
        NexIdProperties properties = new NexIdProperties(
                BASE_URL, "cavgo", "", "", KEY_ID, privateKey, "", "");
        return new Rfc9421Signer(properties);
    }

    private static PublicKey publicKey() throws Exception {
        byte[] encoded = HexFormat.of().parseHex(PUBLIC_HEX);
        boolean signBit = (encoded[31] & 0x80) != 0;
        encoded[31] = (byte) (encoded[31] & 0x7f);
        byte[] littleEndian = new byte[32];
        for (int i = 0; i < 32; i++) {
            littleEndian[i] = encoded[31 - i];
        }
        return KeyFactory.getInstance("Ed25519").generatePublic(new EdECPublicKeySpec(
                NamedParameterSpec.ED25519,
                new EdECPoint(signBit, new BigInteger(1, littleEndian))));
    }
}
