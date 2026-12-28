package com.subdriver.web;

import com.subdriver.riff.RiffBlockedException;
import com.subdriver.riff.RiffService;
import com.subdriver.riff.RiffStream;
import com.subdriver.security.AuthPrincipal;
import com.subdriver.security.AuthService;
import io.javalin.http.Context;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** HTTP routes for the Riff music API under /riff/v1. */
public final class RiffController {
    private final RiffService riff;
    private final AuthService auth;

    public RiffController(RiffService riff, AuthService auth) {
        this.riff = riff;
        this.auth = auth;
    }

    public void sources(Context ctx) {
        requireProfile(ctx);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sources", riff.sources());
        RequestSupport.json(ctx, 200, body);
    }

    public void search(Context ctx) {
        long profileId = requireProfile(ctx);
        int limit = intParam(ctx.queryParam("limit"), 10, 1, 25);
        RequestSupport.json(ctx, 200, riff.search(profileId, ctx.queryParam("q"), ctx.queryParam("source"), limit));
    }

    public void track(Context ctx) {
        long profileId = requireProfile(ctx);
        try {
            RequestSupport.json(ctx, 200, riff.track(profileId, ctx.pathParam("source"), ctx.pathParam("id")));
        } catch (RiffBlockedException e) {
            RequestSupport.json(ctx, 403, blockedBody(e));
        }
    }

    public void stream(Context ctx) {
        long profileId = requireProfile(ctx);
        RiffStream stream;
        try {
            stream = riff.stream(profileId, ctx.pathParam("source"), ctx.pathParam("id"));
        } catch (RiffBlockedException e) {
            RequestSupport.json(ctx, 403, blockedBody(e));
            return;
        }
        ctx.header("Cache-Control", "no-store");
        if (!stream.proxy()) {
            ctx.status(302);
            ctx.header("Location", stream.location());
            return;
        }
        HttpResponse<InputStream> upstream = riff.openStream(stream, ctx.header("Range"));
        int status = upstream.statusCode();
        if (status < 200 || status >= 300 && status != 206) {
            try {
                upstream.body().close();
            } catch (IOException ignored) {
                // Nothing else to close.
            }
            throw new ApiException(502, "RIFF_STREAM_FAILED", "Audio stream returned HTTP " + status + ".");
        }
        ctx.status(status);
        upstream.headers().firstValue("Content-Type").ifPresent(ctx::contentType);
        upstream.headers().firstValue("Content-Length").ifPresent(value -> ctx.header("Content-Length", value));
        upstream.headers().firstValue("Accept-Ranges").ifPresent(value -> ctx.header("Accept-Ranges", value));
        upstream.headers().firstValue("Content-Range").ifPresent(value -> ctx.header("Content-Range", value));
        ctx.result(upstream.body());
    }

    private long requireProfile(Context ctx) {
        AuthPrincipal principal = RequestSupport.principal(ctx, auth);
        if (principal.profile() == null) {
            throw new ApiException(401, "PROFILE_TOKEN_REQUIRED",
                    "Riff routes require a profile token. Sign in with profileId (and PIN) to get one.");
        }
        return principal.profile().id();
    }

    private static Map<String, Object> blockedBody(RiffBlockedException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "AGE_RESTRICTED");
        body.put("message", e.getMessage());
        body.put("source", e.source());
        body.put("id", e.id());
        body.put("profileId", e.profileId());
        body.put("ageTier", e.ageTier().name());
        body.put("rule", e.decision().rule());
        body.put("reason", e.decision().reason());
        return body;
    }

    private static int intParam(String raw, int fallback, int min, int max) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new ApiException(400, "RIFF_INVALID_LIMIT", "limit must be an integer from " + min + " to " + max + ".");
        }
        if (value < min || value > max) {
            throw new ApiException(400, "RIFF_INVALID_LIMIT", "limit must be from " + min + " to " + max + ".");
        }
        return value;
    }
}
