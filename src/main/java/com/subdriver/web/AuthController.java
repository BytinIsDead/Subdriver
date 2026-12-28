package com.subdriver.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.subdriver.model.Account;
import com.subdriver.model.AccountRole;
import com.subdriver.security.AuthPrincipal;
import com.subdriver.security.AuthService;
import io.javalin.http.Context;

import java.util.LinkedHashMap;
import java.util.Map;

/** /subdriver/api/auth/* routes. */
public final class AuthController {
    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    public void register(Context ctx) {
        ObjectNode body = RequestSupport.objectBody(ctx);
        String username = RequestSupport.optionalText(body, "username", "INVALID_USERNAME");
        String password = rawText(body, "password");
        String roleText = RequestSupport.optionalText(body, "role", "INVALID_ROLE");
        AccountRole role = AuthService.parseRole(roleText);

        // The first account bootstraps the server. Later accounts need an admin account token.
        AuthPrincipal actor = auth.setupRequired() ? null : RequestSupport.adminAccount(ctx, auth);
        Account account = auth.register(username, password, role, actor);
        RequestSupport.json(ctx, 201, account);
    }

    public void login(Context ctx) {
        ObjectNode body = RequestSupport.objectBody(ctx);
        String username = rawText(body, "username");
        String password = rawText(body, "password");

        Long profileId = null;
        if (body.has("profileId") && !body.get("profileId").isNull()) {
            JsonNode profileNode = body.get("profileId");
            if (!profileNode.isIntegralNumber()) {
                throw new ApiException(400, "INVALID_PROFILE_ID", "profileId must be an integer.");
            }
            profileId = profileNode.asLong();
        }
        String pin = null;
        if (body.has("pin") && !body.get("pin").isNull()) {
            JsonNode pinNode = body.get("pin");
            if (!pinNode.isTextual()) {
                throw new ApiException(400, "INVALID_PIN", "PIN must be a string.");
            }
            pin = pinNode.asText();
        }
        String label = RequestSupport.optionalText(body, "label", "INVALID_LABEL");

        AuthService.LoginResult result = auth.login(
                username == null ? "" : username.trim(),
                password,
                profileId,
                pin,
                label
        );
        RequestSupport.json(ctx, 200, result);
    }

    public void me(Context ctx) {
        AuthPrincipal principal = RequestSupport.principal(ctx, auth);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account", principal.account());
        body.put("profile", principal.profile());
        body.put("tokenScope", principal.isProfileScoped() ? "PROFILE" : "ACCOUNT");
        body.put("expiresAt", principal.expiresAt());
        RequestSupport.json(ctx, 200, body);
    }

    public void logout(Context ctx) {
        AuthPrincipal principal = RequestSupport.principal(ctx, auth);
        auth.logout(principal);
        ctx.status(204);
    }

    /** Returns the string value without trimming (passwords must match exactly). */
    private static String rawText(ObjectNode body, String field) {
        JsonNode node = body.get(field);
        return node != null && node.isTextual() ? node.asText() : null;
    }
}
