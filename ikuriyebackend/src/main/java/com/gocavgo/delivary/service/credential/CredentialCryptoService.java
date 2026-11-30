package com.gocavgo.delivary.service.credential;

import com.gocavgo.delivary.config.nexid.NexIdProperties;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Hashing and encryption for provisioning material.
 *
 * <p>Hashes are deterministic lookup keys. Encryption is only for the controlled
 * provisioning flow; binding decrypts in memory and never writes plaintext back.
 */
@Service
public final class CredentialCryptoService {

    /** Crockford Base32 without I, L, O, U. */
    private static final char[] PUBLIC_CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec encryptionKey;

    public CredentialCryptoService(NexIdProperties properties) {
        SecretKeySpec key = null;
        String encoded = properties.provisioningEncryptionKey;
        if (encoded != null && !encoded.isBlank()) {
            byte[] raw = decodeAnyBase64(encoded.trim());
            if (raw.length != 32) {
                throw new IllegalStateException("NEXID_PROVISIONING_ENCRYPTION_KEY must be 32 bytes");
            }
            key = new SecretKeySpec(raw, "AES");
        }
        this.encryptionKey = key;
    }

    public boolean isEncryptionConfigured() {
        return encryptionKey != null;
    }

    public String sha256Hex(String value) {
        if (value == null) return "";
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public String normalizePublicCode(String code) {
        if (code == null) return "";
        return code.toUpperCase(java.util.Locale.ROOT)
                .replace("-", "")
                .replace(" ", "")
                .replace("\t", "");
    }

    public String generatePublicCode() {
        StringBuilder code = new StringBuilder(6);
        for (int i = 0; i < 6; i++) {
            code.append(PUBLIC_CODE_ALPHABET[RANDOM.nextInt(PUBLIC_CODE_ALPHABET.length)]);
        }
        return code.toString();
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || encryptionKey == null) {
            if (encryptionKey == null) {
                throw new IllegalStateException("Provisioning encryption key is not configured");
            }
            return null;
        }
        try {
            byte[] iv = new byte[IV_LENGTH];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            throw new IllegalStateException("Credential encryption failed", e);
        }
    }

    public String decrypt(String ciphertext) {
        if (ciphertext == null) return null;
        if (encryptionKey == null) {
            throw new IllegalStateException("Provisioning encryption key is not configured");
        }
        try {
            byte[] combined = Base64.getDecoder().decode(ciphertext);
            if (combined.length <= IV_LENGTH) {
                throw new IllegalArgumentException("malformed encrypted credential");
            }
            byte[] iv = Arrays.copyOfRange(combined, 0, IV_LENGTH);
            byte[] encrypted = Arrays.copyOfRange(combined, IV_LENGTH, combined.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("Credential decryption failed", e);
        }
    }

    public String coarse(double value, int decimals) {
        double factor = Math.pow(10, decimals);
        return String.valueOf(Math.round(value * factor) / factor);
    }

    private static byte[] decodeAnyBase64(String value) {
        try {
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            String padded = value;
            int remainder = padded.length() % 4;
            if (remainder != 0) padded += "=".repeat(4 - remainder);
            return Base64.getUrlDecoder().decode(padded);
        }
    }
}
