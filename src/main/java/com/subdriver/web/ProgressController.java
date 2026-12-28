package com.subdriver.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.subdriver.model.WatchProgress;
import com.subdriver.repository.ProgressRepository;
import com.subdriver.security.AuthPrincipal;
import com.subdriver.security.AuthService;
import io.javalin.http.Context;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** /subdriver/api/progress/* routes for cross-device resume state. */
public final class ProgressController {
    private static final Pattern VIDEO_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final long MAX_SECONDS = 10_000_000L;
    private static final int DEFAULT_LIMIT = 200;
    private static final int MAX_LIMIT = 1000;

    private final AuthService auth;
    private final ProgressRepository progress;

    public ProgressController(AuthService auth, ProgressRepository progress) {
        this.auth = auth;
        this.progress = progress;
    }

    public void list(Context ctx) {
        long profileId = requireProfileToken(ctx);
        int limit = DEFAULT_LIMIT;
        String rawLimit = ctx.queryParam("limit");
        if (rawLimit != null && !rawLimit.isBlank()) {
            try {
                limit = Integer.parseInt(rawLimit.trim());
            } catch (NumberFormatException e) {
                throw new ApiException(400, "INVALID_LIMIT", "limit must be an integer from 1 to " + MAX_LIMIT + ".");
            }
            if (limit < 1 || limit > MAX_LIMIT) {
                throw new ApiException(400, "INVALID_LIMIT", "limit must be an integer from 1 to " + MAX_LIMIT + ".");
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("profileId", profileId);
        body.put("items", progress.list(profileId, limit));
        RequestSupport.json(ctx, 200, body);
    }

    public void get(Context ctx) {
        long profileId = requireProfileToken(ctx);
        String videoId = requireVideoId(ctx);
        WatchProgress item = progress.find(profileId, videoId)
                .orElseThrow(() -> new ApiException(404, "PROGRESS_NOT_FOUND", "No saved progress for this video."));
        RequestSupport.json(ctx, 200, item);
    }

    public void put(Context ctx) {
        long profileId = requireProfileToken(ctx);
        String videoId = requireVideoId(ctx);
        ObjectNode body = RequestSupport.objectBody(ctx);

        long positionSeconds = requiredSeconds(body, "positionSeconds");
        long durationSeconds = optionalSeconds(body, "durationSeconds", 0L);

        boolean completed;
        if (body.has("completed") && !body.get("completed").isNull()) {
            JsonNode completedNode = body.get("completed");
            if (!completedNode.isBoolean()) {
                throw new ApiException(400, "INVALID_PROGRESS", "completed must be true or false.");
            }
            completed = completedNode.asBoolean();
        } else {
            completed = durationSeconds > 0 && positionSeconds * 10 >= durationSeconds * 9;
        }

        WatchProgress saved = progress.upsert(profileId, videoId, positionSeconds, durationSeconds, completed);
        RequestSupport.json(ctx, 200, saved);
    }

    public void delete(Context ctx) {
        long profileId = requireProfileToken(ctx);
        String videoId = requireVideoId(ctx);
        progress.delete(profileId, videoId);
        ctx.status(204);
    }

    private long requireProfileToken(Context ctx) {
        AuthPrincipal principal = RequestSupport.principal(ctx, auth);
        if (principal.profile() == null) {
            throw new ApiException(403, "PROFILE_TOKEN_REQUIRED",
                    "Progress requires a profile token. Sign in with profileId and PIN when needed.");
        }
        return principal.profile().id();
    }

    private static String requireVideoId(Context ctx) {
        String videoId = ctx.pathParam("videoId");
        if (videoId == null || !VIDEO_ID_PATTERN.matcher(videoId).matches()) {
            throw new ApiException(400, "INVALID_VIDEO_ID",
                    "videoId must be 1 to 64 characters using letters, digits, underscore, or hyphen.");
        }
        return videoId;
    }

    private static long requiredSeconds(ObjectNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isIntegralNumber()) {
            throw new ApiException(400, "INVALID_PROGRESS", field + " is required and must be an integer.");
        }
        return checkSeconds(node.asLong(), field);
    }

    private static long optionalSeconds(ObjectNode body, String field, long fallback) {
        if (!body.has(field) || body.get(field).isNull()) {
            return fallback;
        }
        JsonNode node = body.get(field);
        if (!node.isIntegralNumber()) {
            throw new ApiException(400, "INVALID_PROGRESS", field + " must be an integer.");
        }
        return checkSeconds(node.asLong(), field);
    }

    private static long checkSeconds(long value, String field) {
        if (value < 0 || value > MAX_SECONDS) {
            throw new ApiException(400, "INVALID_PROGRESS",
                    field + " must be between 0 and " + MAX_SECONDS + " seconds.");
        }
        return value;
    }
}
