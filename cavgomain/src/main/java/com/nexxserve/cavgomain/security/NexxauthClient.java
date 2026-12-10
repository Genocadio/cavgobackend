package com.nexxserve.cavgomain.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Client for the Nexxauth organisation API, authenticated as the SERVER client
 * (static {@code nx_} token). The backend uses it to keep local users in sync
 * with Nexxauth — the authoritative identity + roles store.
 *
 * <p>Users are NOT created by the backend — the apps register them directly
 * against Nexxauth. This client only reads, updates roles on, or disables
 * existing users.
 */
@Component
public class NexxauthClient {

    private static final Logger log = LoggerFactory.getLogger(NexxauthClient.class);

    private final String orgBaseUrl;
    private final String clientId;
    private final String clientToken;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.ALWAYS)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public NexxauthClient(
            @Value("${nexxauth.base-url}") String baseUrl,
            @Value("${nexxauth.client-id}") String clientId,
            @Value("${nexxauth.client-token}") String clientToken
    ) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("nexxauth.base-url is not configured (NEXXAUTH_BASE_URL)");
        }
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalStateException("nexxauth.client-id is not configured (NEXXAUTH_CLIENT_ID)");
        }
        if (clientToken == null || clientToken.isBlank()) {
            throw new IllegalStateException("nexxauth.client-token is not configured (NEXXAUTH_CLIENT_TOKEN)");
        }
        // Organisation is resolved from the X-Client-Id header — no numeric
        // org id is needed in the URL. The SERVER client's own credentials
        // scope every request to the correct organisation.
        this.orgBaseUrl = baseUrl.replaceAll("/+$", "") + "/organisations";
        this.clientId = clientId;
        this.clientToken = clientToken;
        log.info("Nexxauth SERVER client initialised — org endpoint: {}", this.orgBaseUrl);
    }

    public OrgUser getUser(Long userId) {
        var json = request("GET", orgBaseUrl + "/users/" + userId, null);
        return parseUser(json);
    }

    /**
     * Lists the organisation's users. Used to show the current super
     * administrators so one can be removed without knowing their id.
     */
    public List<OrgUser> listUsers() {
        var json = request("GET", orgBaseUrl + "/users", null);
        return parseUsers(json);
    }

    /**
     * Replaces a user's organisation roles in Nexxauth. Nexxauth's PATCH
     * endpoint accepts numeric {@code roleIds}, not role names; an unknown
     * field is silently ignored, which left stale roles in place. Resolve the
     * provisioned role names to their IDs first so the update actually takes
     * effect.
     */
    public void updateUserRoles(Long userId, List<String> roles) {
        Map<String, Long> roleIdsByName = new HashMap<>();
        for (OrgRole role : listRoles()) {
            roleIdsByName.put(role.name().toUpperCase(Locale.ROOT), role.id());
        }

        ObjectNode body = objectMapper.createObjectNode();
        ArrayNode roleIdsNode = body.putArray("roleIds");
        for (String role : roles) {
            Long roleId = roleIdsByName.get(role.toUpperCase(Locale.ROOT));
            if (roleId == null) {
                throw new IllegalArgumentException("Nexxauth role not provisioned: " + role);
            }
            roleIdsNode.add(roleId);
        }
        request("PATCH", orgBaseUrl + "/users/" + userId, body);
    }

    public void setUserEnabled(Long userId, boolean enabled) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("enabled", enabled);
        request("PATCH", orgBaseUrl + "/users/" + userId, body);
    }

    public List<OrgRole> listRoles() {
        var json = request("GET", orgBaseUrl + "/roles", null);
        return parseRoles(json);
    }

    public OrgRole createRole(String name, List<String> permissions, boolean isDefault) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("name", name);
        ArrayNode permissionsNode = body.putArray("permissions");
        if (permissions != null) permissions.forEach(permissionsNode::add);
        body.put("isDefault", isDefault);

        var json = request("POST", orgBaseUrl + "/roles", body);
        return parseRole(json);
    }

    public OrgRole updateRole(Long roleId, String name, List<String> permissions, Boolean isDefault) {
        ObjectNode body = objectMapper.createObjectNode();
        if (name != null) body.put("name", name);
        if (permissions != null) {
            ArrayNode permissionsNode = body.putArray("permissions");
            permissions.forEach(permissionsNode::add);
        }
        if (isDefault != null) body.put("isDefault", isDefault);

        var json = request("PATCH", orgBaseUrl + "/roles/" + roleId, body);
        return parseRole(json);
    }

    public void deleteRole(Long roleId) {
        request("DELETE", orgBaseUrl + "/roles/" + roleId, null);
    }

    private String request(String method, String url, ObjectNode body) {
        try {
            var builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + clientToken)
                    .header("X-Client-Id", clientId)
                    .header("Content-Type", "application/json");

            if (body != null) {
                builder.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }

            var response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            String responseBody = response.body() == null ? "" : response.body();

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String message = extractErrorMessage(responseBody);
                log.warn("Nexxauth {} {} failed ({}): {}", method, url, response.statusCode(), message);
                throw new NexxauthApiException(response.statusCode(), message);
            }
            return responseBody;
        } catch (NexxauthApiException e) {
            throw e;
        } catch (Exception e) {
            // Some Java exceptions (e.g. ConnectException) have a null message;
            // include the class and cause so failures are diagnosable.
            log.error("Nexxauth {} {} failed: {}: {}", method, url,
                    e.getClass().getSimpleName(), e.getMessage(), e);
            throw new NexxauthApiException(0, "Nexxauth request failed: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    private String extractErrorMessage(String responseBody) {
        try {
            var node = objectMapper.readTree(responseBody);
            var message = node.path("message").asText();
            return message.isBlank() ? node.path("error").asText("Unknown error") : message;
        } catch (Exception e) {
            return "Unknown error";
        }
    }

    private OrgUser parseUser(String json) {
        try {
            return parseUserNode(objectMapper.readTree(json));
        } catch (Exception e) {
            log.error("Failed to parse Nexxauth user response: {}", e.getMessage());
            throw new NexxauthApiException(0, "Failed to parse Nexxauth user response");
        }
    }

    private List<OrgUser> parseUsers(String json) {
        try {
            var users = new ArrayList<OrgUser>();
            var root = objectMapper.readTree(json);
            var nodes = root.isArray() ? root : root.path("content");
            if (nodes.isArray()) {
                for (JsonNode node : nodes) {
                    users.add(parseUserNode(node));
                }
            }
            return users;
        } catch (Exception e) {
            log.error("Failed to parse Nexxauth users response: {}", e.getMessage());
            throw new NexxauthApiException(0, "Failed to parse Nexxauth users response");
        }
    }

    private static OrgUser parseUserNode(JsonNode node) {
        var roles = new ArrayList<String>();
        node.path("roles").forEach(r -> roles.add(r.asText()));
        var authTypes = new ArrayList<String>();
        node.path("authTypes").forEach(r -> authTypes.add(r.asText()));
        return new OrgUser(
                node.path("id").asLong(),
                text(node, "firstName"),
                text(node, "lastName"),
                text(node, "email"),
                text(node, "phone"),
                text(node, "username"),
                node.path("enabled").asBoolean(true),
                roles,
                authTypes
        );
    }

    private static String text(JsonNode node, String field) {
        var value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    private List<OrgRole> parseRoles(String json) {
        try {
            var roles = new ArrayList<OrgRole>();
            var root = objectMapper.readTree(json);
            if (root.isArray()) {
                for (JsonNode node : root) {
                    roles.add(parseRoleNode(node));
                }
            }
            return roles;
        } catch (Exception e) {
            log.error("Failed to parse Nexxauth roles response: {}", e.getMessage());
            throw new NexxauthApiException(0, "Failed to parse Nexxauth roles response");
        }
    }

    private OrgRole parseRole(String json) {
        try {
            return parseRoleNode(objectMapper.readTree(json));
        } catch (Exception e) {
            log.error("Failed to parse Nexxauth role response: {}", e.getMessage());
            throw new NexxauthApiException(0, "Failed to parse Nexxauth role response");
        }
    }

    private static OrgRole parseRoleNode(JsonNode node) {
        var permissions = new ArrayList<String>();
        node.path("permissions").forEach(p -> permissions.add(p.asText()));
        return new OrgRole(
                node.path("id").asLong(),
                node.path("name").asText(),
                permissions,
                node.path("isDefault").asBoolean(false)
        );
    }

    public record OrgUser(
            Long id,
            String firstName,
            String lastName,
            String email,
            String phone,
            String username,
            boolean enabled,
            List<String> roles,
            List<String> authTypes
    ) {
    }

    public record OrgRole(
            Long id,
            String name,
            List<String> permissions,
            boolean isDefault
    ) {
    }

    public static class NexxauthApiException extends RuntimeException {
        private final int status;

        public NexxauthApiException(int status, String message) {
            super(message);
            this.status = status;
        }

        public NexxauthApiException(int status, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
        }

        public int getStatus() {
            return status;
        }
    }
}
