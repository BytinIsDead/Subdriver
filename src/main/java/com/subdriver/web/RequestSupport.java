package com.subdriver.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.subdriver.security.AuthPrincipal;
import com.subdriver.security.AuthService;
import com.subdriver.util.Json;
import io.javalin.http.Context;

import java.util.LinkedHashMap;
import java.util.Map;

/** Shared request parsing, authentication guards, and JSON responses. */
public final class RequestSupport {
    private RequestSupport() {
    }

    public static ObjectNode objectBody(Context ctx) {
        String body = ctx.body();
        if (body == null || body.isBlank()) {
            throw new ApiException(400, "INVALID_JSON", "A JSON object body is required.");
        }
        try {
            JsonNode node = Json.MAPPER.readTree(body);
            if (node == null || !node.isObject()) {
                throw new ApiException(400, "INVALID_JSON", "The request body must be a JSON object.");
            }
            return (ObjectNode) node;
        } catch (JsonProcessingException e) {
            throw new ApiException(400, "INVALID_JSON", "The request body is not valid JSON.");
        }
    }

    public static AuthPrincipal principal(Context ctx, AuthService auth) {
        return auth.authenticate(ctx.header("Authorization"));
    }

    public static AuthPrincipal accountToken(Context ctx, AuthService auth) {
        AuthPrincipal principal = principal(ctx, auth);
        if (principal.profile() != null) {
            throw new ApiException(403, "ACCOUNT_TOKEN_REQUIRED",
                    "Profile tokens cannot use this endpoint. Sign in with the account token.");
        }
        return principal;
    }

    public static AuthPrincipal adminAccount(Context ctx, AuthService auth) {
        AuthPrincipal principal = principal(ctx, auth);
        if (!auth.isAdminAccount(principal)) {
            throw new ApiException(403, "ADMIN_REQUIRED", "An admin account token is required.");
        }
        return principal;
    }

    /** Returns null when the field is absent or null. Non-string values are rejected. */
    public static String optionalText(ObjectNode body, String field, String errorCode) {
        if (!body.has(field) || body.get(field).isNull()) {
            return null;
        }
        JsonNode node = body.get(field);
        if (!node.isTextual()) {
            throw new ApiException(400, errorCode, field + " must be a string.");
        }
        return node.asText().trim();
    }

    public static long pathId(Context ctx, String code, String message) {
        String raw = ctx.pathParam("id");
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new ApiException(404, code, message);
        }
    }

    public static void json(Context ctx, int status, Object body) {
        ctx.header("Cache-Control", "no-store");
        ctx.status(status);
        ctx.contentType("application/json");
        ctx.result(Json.write(body));
    }

    public static void error(Context ctx, int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message);
        json(ctx, status, body);
    }
}
