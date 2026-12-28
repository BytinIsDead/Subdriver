package com.subdriver.web;

import com.subdriver.config.AppConfig;
import com.subdriver.security.AuthService;
import io.javalin.http.Context;

import java.util.LinkedHashMap;
import java.util.Map;

/** Unauthenticated status and health endpoints. */
public final class PublicController {
    private final AuthService auth;

    public PublicController(AuthService auth) {
        this.auth = auth;
    }

    /** Minimal public status. Counts and instance details stay behind the admin login. */
    public void status(Context ctx) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", AppConfig.NAME);
        body.put("version", AppConfig.VERSION);
        body.put("setupRequired", auth.setupRequired());
        RequestSupport.json(ctx, 200, body);
    }

    public void healthz(Context ctx) {
        RequestSupport.json(ctx, 200, Map.of("status", "UP"));
    }
}
