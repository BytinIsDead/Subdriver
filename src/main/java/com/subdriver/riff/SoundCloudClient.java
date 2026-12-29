package com.subdriver.riff;

import com.fasterxml.jackson.databind.JsonNode;
import com.subdriver.service.VideoMetadata;
import com.subdriver.util.Json;
import com.subdriver.web.ApiException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Official SoundCloud API client (OAuth 2.1 client credentials). Needs an app client ID
 * and secret from SoundCloud. Tokens are cached in memory and reused.
 */
public final class SoundCloudClient {
    private static final String DEFAULT_API_BASE = "https://api.soundcloud.com";
    private static final String DEFAULT_AUTH_BASE = "https://secure.soundcloud.com";
    private static final Pattern TRACK_ID = Pattern.compile("^\\d{1,20}$");

    private final HttpClient http;
    private final Duration timeout;
    private final String userAgent;
    private final String clientId;
    private final String clientSecret;
    private final String apiBase;
    private final String authBase;
    private String token;
    private Instant tokenExpiry = Instant.EPOCH;

    public SoundCloudClient(HttpClient http, Duration timeout, String userAgent, String clientId, String clientSecret) {
        this(http, timeout, userAgent, clientId, clientSecret, DEFAULT_API_BASE, DEFAULT_AUTH_BASE);
    }

    SoundCloudClient(HttpClient http, Duration timeout, String userAgent, String clientId, String clientSecret,
                     String apiBase, String authBase) {
        this.http = http;
        this.timeout = timeout;
        this.userAgent = userAgent;
        this.clientId = clientId == null ? "" : clientId.trim();
        this.clientSecret = clientSecret == null ? "" : clientSecret.trim();
        this.apiBase = stripSlash(apiBase);
        this.authBase = stripSlash(authBase);
    }

    public boolean available() {
        return !clientId.isEmpty() && !clientSecret.isEmpty();
    }

    public List<RiffItem> search(String query, int limit) {
        requireConfigured();
        String path = "/tracks?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8).replace("+", "%20")
                + "&access=playable&limit=" + limit + "&linked_partitioning=true";
        JsonNode root = apiGet(path);
        JsonNode collection = root.has("collection") ? root.get("collection") : root;
        List<RiffItem> items = new ArrayList<>();
        if (collection.isArray()) {
            for (JsonNode track : collection) {
                if (items.size() >= limit) {
                    break;
                }
                RiffItem item = toItem(track, true);
                if (item != null) {
                    items.add(item);
                }
            }
        }
        return items;
    }

    public RiffItem track(String id) {
        requireConfigured();
        validateId(id);
        JsonNode track = apiGet("/tracks/" + id);
        RiffItem item = toItem(track, false);
        if (item == null) {
            throw new ApiException(404, "RIFF_TRACK_NOT_FOUND", "SoundCloud track not found.");
        }
        return item;
    }

    public RiffStream stream(String id) {
        requireConfigured();
        validateId(id);
        JsonNode streams = apiGet("/tracks/" + id + "/streams");
        String[] candidates = {"preview_mp3_128_url", "hls_mp3_128_url", "hls_aac_160_url"};
        ApiException last = new ApiException(404, "RIFF_NO_STREAM", "SoundCloud has no streamable audio for this track.");
        for (String field : candidates) {
            String url = VideoMetadata.text(streams, field);
            if (url == null) {
                continue;
            }
            RiffStream resolved = resolve(url);
            if (resolved != null) {
                return resolved;
            }
            last = new ApiException(502, "RIFF_STREAM_FAILED", "SoundCloud stream did not answer.");
        }
        throw last;
    }

    public HttpResponse<InputStream> openStream(RiffStream stream, String range) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(stream.location()))
                .timeout(timeout)
                .header("User-Agent", userAgent)
                .header("Accept", "*/*")
                .GET();
        if (stream.authorization() != null) {
            builder.header("Authorization", stream.authorization());
        }
        if (range != null && !range.isBlank()) {
            builder.header("Range", range);
        }
        try {
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new ApiException(502, "RIFF_STREAM_FAILED", "SoundCloud stream could not be reached.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(502, "RIFF_STREAM_FAILED", "SoundCloud stream request was interrupted.");
        }
    }

    /** Follows redirects so the final media URL can be fetched with or without the OAuth header. */
    private RiffStream resolve(String rawUrl) {
        URI current;
        try {
            current = URI.create(rawUrl);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String auth = "OAuth " + accessToken(false);
        for (int hop = 0; hop < 5; hop++) {
            if (!allowedStreamHost(current)) {
                return null;
            }
            HttpRequest.Builder builder = HttpRequest.newBuilder(current)
                    .timeout(timeout)
                    .header("User-Agent", userAgent)
                    .header("Accept", "*/*")
                    .GET();
            boolean needsAuth = requiresAuth(current);
            if (needsAuth) {
                builder.header("Authorization", auth);
            }
            try {
                HttpResponse<InputStream> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                response.body().close();
                if (status >= 300 && status < 400) {
                    String location = response.headers().firstValue("Location").orElse(null);
                    if (location == null) {
                        return null;
                    }
                    current = current.resolve(location);
                    continue;
                }
                if (status >= 200 && status < 300) {
                    return RiffStream.proxy(current.toString(), needsAuth ? auth : null);
                }
                return null;
            } catch (IOException e) {
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private JsonNode apiGet(String path) {
        String tokenValue = accessToken(false);
        HttpResponse<String> response = sendApi(path, tokenValue);
        if (response.statusCode() == 401) {
            tokenValue = accessToken(true);
            response = sendApi(path, tokenValue);
        }
        if (response.statusCode() == 404) {
            throw new ApiException(404, "RIFF_TRACK_NOT_FOUND", "SoundCloud track not found.");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "SoundCloud API returned HTTP " + response.statusCode() + ".");
        }
        try {
            return Json.MAPPER.readTree(response.body());
        } catch (IOException e) {
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "SoundCloud API returned invalid JSON.");
        }
    }

    private HttpResponse<String> sendApi(String path, String tokenValue) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(apiBase + path))
                .timeout(timeout)
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .header("Authorization", "OAuth " + tokenValue)
                .GET()
                .build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "SoundCloud API could not be reached.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "SoundCloud API request was interrupted.");
        }
    }

    private synchronized String accessToken(boolean force) {
        if (!force && token != null && Instant.now().isBefore(tokenExpiry)) {
            return token;
        }
        String basic = Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create(authBase + "/oauth/token"))
                .timeout(timeout)
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .header("Authorization", "Basic " + basic)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials", StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE",
                        "SoundCloud token request returned HTTP " + response.statusCode() + ".");
            }
            JsonNode body = Json.MAPPER.readTree(response.body());
            String value = VideoMetadata.text(body, "access_token");
            if (value == null) {
                throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "SoundCloud token response had no access_token.");
            }
            long expiresIn = body.path("expires_in").asLong(3600);
            token = value;
            tokenExpiry = Instant.now().plusSeconds(Math.max(30, expiresIn - 60));
            return token;
        } catch (IOException e) {
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "SoundCloud token request failed.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "SoundCloud token request was interrupted.");
        }
    }

    private static RiffItem toItem(JsonNode track, boolean fromSearch) {
        if (track == null || !track.isObject()) {
            return null;
        }
        String id = VideoMetadata.text(track, "id");
        JsonNode idNode = track.get("id");
        if (id == null && idNode != null && idNode.isIntegralNumber()) {
            id = idNode.asText();
        }
        if (id == null) {
            String urn = VideoMetadata.text(track, "urn");
            if (urn != null && urn.lastIndexOf(':') >= 0) {
                id = urn.substring(urn.lastIndexOf(':') + 1);
            }
        }
        if (id == null || !TRACK_ID.matcher(id).matches()) {
            return null;
        }
        if (fromSearch && !"playable".equals(VideoMetadata.text(track, "access"))) {
            return null;
        }
        String title = VideoMetadata.text(track, "title");
        String artist = VideoMetadata.text(track, "metadata_artist");
        if (artist == null) {
            artist = VideoMetadata.text(track.path("user"), "username", "full_name");
        }
        Integer duration = null;
        JsonNode durationNode = track.get("duration");
        if (durationNode != null && durationNode.isNumber()) {
            duration = (int) Math.round(durationNode.asDouble() / 1000.0);
        }
        return new RiffItem(
                RiffItem.SOUNDCLOUD,
                id,
                "track",
                title,
                artist,
                null,
                VideoMetadata.text(track, "artwork_url"),
                duration,
                VideoMetadata.text(track, "permalink_url"),
                RiffItem.streamPath(RiffItem.SOUNDCLOUD, id),
                false
        );
    }

    private void requireConfigured() {
        if (!available()) {
            throw new ApiException(503, "RIFF_SOURCE_NOT_CONFIGURED",
                    "SoundCloud is not configured. Set RIFF_SOUNDCLOUD_CLIENT_ID and RIFF_SOUNDCLOUD_CLIENT_SECRET.");
        }
    }

    private static void validateId(String id) {
        if (id == null || !TRACK_ID.matcher(id).matches()) {
            throw new ApiException(404, "RIFF_TRACK_NOT_FOUND", "SoundCloud track not found.");
        }
    }

    private static boolean allowedStreamHost(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        return ("https".equals(scheme) || "http".equals(scheme))
                && (host.equals("soundcloud.com") || host.endsWith(".soundcloud.com")
                || host.endsWith(".sndcdn.com"));
    }

    private static boolean requiresAuth(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        return host.equals("api.soundcloud.com") || host.equals("secure.soundcloud.com");
    }

    private static String stripSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
