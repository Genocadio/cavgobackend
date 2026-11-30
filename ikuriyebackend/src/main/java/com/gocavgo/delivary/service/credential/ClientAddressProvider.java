package com.gocavgo.delivary.service.credential;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Hashes the caller address for rate limiting; raw IPs are never persisted. */
@Component
@RequiredArgsConstructor
public class ClientAddressProvider {

    private final CredentialCryptoService crypto;

    public String currentIpHash() {
        RequestAttributesHolder holder = new RequestAttributesHolder();
        if (holder.request == null) return null;
        String forwarded = holder.request.getHeader("X-Forwarded-For");
        String address = null;
        if (forwarded != null && !forwarded.isBlank()) {
            address = forwarded.split(",")[0].trim();
        }
        if (address == null || address.isBlank()) {
            address = holder.request.getRemoteAddr();
        }
        return address == null || address.isBlank() ? null : crypto.sha256Hex(address);
    }

    private static final class RequestAttributesHolder {
        private final HttpServletRequest request;

        private RequestAttributesHolder() {
            var attributes = RequestContextHolder.getRequestAttributes();
            this.request = attributes instanceof ServletRequestAttributes servlet
                    ? servlet.getRequest() : null;
        }
    }
}
