package com.gocavgo.delivary.config.nexid;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * NexID connection settings. All secret values come from the environment; none
 * are logged or exposed through GraphQL/actuator.
 */
@Component
public class NexIdProperties {

    public final String baseUrl;
    public final String audience;
    public final String jwt;
    public final String tokenFile;
    public final String requestKeyKid;
    public final String requestKeyPrivate;
    public final String requestKeyFile;
    public final String provisioningEncryptionKey;

    public NexIdProperties(
            @Value("${nexid.base-url:}") String baseUrl,
            @Value("${nexid.audience:cavgo}") String audience,
            @Value("${nexid.jwt:}") String jwt,
            @Value("${nexid.token-file:}") String tokenFile,
            @Value("${nexid.request-key-kid:}") String requestKeyKid,
            @Value("${nexid.request-key-private:}") String requestKeyPrivate,
            @Value("${nexid.request-key-file:}") String requestKeyFile,
            @Value("${nexid.provisioning-encryption-key:}") String provisioningEncryptionKey
    ) {
        this.baseUrl = baseUrl == null || baseUrl.isBlank()
                ? "" : baseUrl.replaceAll("/+$", "");
        this.audience = audience == null || audience.isBlank() ? "cavgo" : audience;
        this.jwt = jwt == null ? "" : jwt.trim();
        this.tokenFile = tokenFile == null ? "" : tokenFile.trim();
        this.requestKeyKid = requestKeyKid == null ? "" : requestKeyKid.trim();
        this.requestKeyPrivate = requestKeyPrivate == null ? "" : requestKeyPrivate.trim();
        this.requestKeyFile = requestKeyFile == null ? "" : requestKeyFile.trim();
        this.provisioningEncryptionKey = provisioningEncryptionKey == null
                ? "" : provisioningEncryptionKey.trim();
    }

    public boolean isApiConfigured() {
        return !baseUrl.isBlank() && (!jwt.isBlank() || !tokenFile.isBlank());
    }
}
