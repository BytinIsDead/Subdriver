package com.subdriver.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.subdriver.config.AppConfig;
import com.subdriver.model.UpstreamInstance;
import com.subdriver.repository.ProgressRepository;
import com.subdriver.repository.UpstreamInstanceRepository;
import com.subdriver.util.Json;
import com.subdriver.web.ApiException;
import com.subdriver.youtube.YouTubeClient;
import io.javalin.http.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Transparent Piped API passthrough with failover, age enforcement, and QoL filtering.
 *
 * <p>Most routes are forwarded to enabled upstream Piped instances in priority order. A 5xx,
 * 429, or connection failure moves to the next instance. {@code GET /streams/{id}} is the
 * exception: video and stream data come from the custom YouTube client first, and Piped is the
 * backup when that client fails. Successful JSON responses that need filtering are parsed,
 * changed, and sent back. Other responses are streamed through untouched.</p>
 */
public final class PipedPassthroughProxy {
    private static final Logger log = LoggerFactory.getLogger(PipedPassthroughProxy.class);
    private static final Pattern DIRECT_STREAM = Pattern.compile("^/streams/([^/]+)/?$");
    private static final Set<String> COLLECTION_FIELDS = Set.of(
            "items", "relatedStreams", "content", "videos", "streams", "results", "feed"
    );
    private static final Set<String> PASSTHROUGH_RESPONSE_HEADERS = Set.of(
            "content-type", "cache-control", "etag", "last-modified", "expires", "vary", "location", "retry-after"
    );

    private final HttpClient httpClient;
    private final UpstreamInstanceRepository upstreamInstances;
    private final ProfileService profileService;
    private final AgeRatingFilter ageRatingFilter;
    private final QolFilter qolFilter;
    private final ProgressRepository progressRepository;
    private final Duration requestTimeout;
    private final YouTubeClient youtube;

    public PipedPassthroughProxy(HttpClient httpClient,
                                 UpstreamInstanceRepository upstreamInstances,
                                 ProfileService profileService,
                                 AgeRatingFilter ageRatingFilter,
                                 QolFilter qolFilter,
                                 ProgressRepository progressRepository,
                                 Duration requestTimeout,
                                 YouTubeClient youtube) {
        this.httpClient = httpClient;
        this.upstreamInstances = upstreamInstances;
        this.profileService = profileService;
        this.ageRatingFilter = ageRatingFilter;
        this.qolFilter = qolFilter;
        this.progressRepository = progressRepository;
        this.requestTimeout = requestTimeout;
        this.youtube = youtube;
    }

    /**
     * Handles one Piped-compatible request for an authenticated profile.
     */
    public void handle(Context ctx, long profileId) {
        String path = ctx.path();
        if (isManagementPath(path)) {
            throw new ApiException(404, "NOT_FOUND", "No such endpoint.");
        }

        String method = ctx.req().getMethod();
        String requestUri = rawRequestUri(ctx);
        String directVideoId = directVideoId(path);

        ProfileService.ProxyProfile proxyProfile = profileService.loadForProxy(profileId);
        boolean needsAgeInspection = ageRatingFilter.needsInspection(proxyProfile.policy());
        boolean interceptDirect = directVideoId != null && needsAgeInspection;
        boolean interceptCollection = directVideoId == null && isCollectionPath(path)
                && (needsAgeInspection || hasQolWork(proxyProfile.qol()));
        boolean intercept = interceptDirect || interceptCollection;

        String customFailure = null;
        if ("GET".equalsIgnoreCase(method) && directVideoId != null) {
            customFailure = tryCustomVideo(ctx, directVideoId, proxyProfile, interceptDirect);
            if (customFailure == null) {
                return;
            }
        }

        byte[] requestBody = readRequestBody(ctx, method);
        List<UpstreamInstance> targets = upstreamInstances.findEnabled();
        if (targets.isEmpty()) {
            if (customFailure != null) {
                throw new ApiException(502, "UPSTREAM_UNAVAILABLE", customFailure);
            }
            throw new ApiException(503, "NO_UPSTREAM",
                    "No upstream Piped instance is enabled. Add one in the admin dashboard.");
        }

        List<String> failures = new ArrayList<>();
        for (UpstreamInstance target : targets) {
            HttpResponse<InputStream> response;
            try {
                response = send(target, method, requestUri, ctx, requestBody, proxyProfile.upstreamToken());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failures.add(target.name() + ": interrupted");
                break;
            } catch (IOException | IllegalArgumentException e) {
                failures.add(target.name() + ": " + safeMessage(e));
                log.warn("Upstream '{}' could not be reached for {} {}: {}", target.name(), method, path, safeMessage(e));
                continue;
            }

            int status = response.statusCode();
            if (status == 429 || status >= 500) {
                closeQuietly(response.body());
                failures.add(target.name() + ": HTTP " + status);
                log.warn("Upstream '{}' returned HTTP {} for {} {}. Moving to the next instance.",
                        target.name(), status, method, path);
                continue;
            }

            relay(ctx, response, proxyProfile, directVideoId, intercept, interceptDirect);
            return;
        }

        log.warn("All upstream attempts failed for {} {}: {}", method, path, String.join("; ", failures));
        throw new ApiException(502, "UPSTREAM_UNAVAILABLE", "No upstream Piped instance returned a usable response.");
    }

    /**
     * Serves {@code GET /streams/{id}} from the custom YouTube client. Returns null when it was
     * served, or a failure message so the request can try Piped (or report the reason).
     */
    private String tryCustomVideo(Context ctx, String videoId, ProfileService.ProxyProfile proxyProfile,
                                  boolean interceptDirect) {
        ObjectNode root;
        try {
            root = youtube.fetchVideo(videoId);
        } catch (YouTubeClient.YouTubeException e) {
            if (e.status() == 404) {
                throw new ApiException(404, "VIDEO_NOT_FOUND", e.getMessage());
            }
            log.debug("Custom YouTube parser failed for /streams/{}: {}", videoId, e.getMessage());
            return e.getMessage();
        }
        if (interceptDirect) {
            AgeRatingFilter.Decision decision = ageRatingFilter.inspectVideo(root, proxyProfile.policy());
            if (!decision.allowed()) {
                writeAgeBlocked(ctx, videoId, proxyProfile, decision);
                return null;
            }
            int removed = filterCollections(root, proxyProfile, watchedIds(proxyProfile));
            if (removed > 0) {
                ctx.header("X-Subdriver-Filtered", Integer.toString(removed));
            }
        }
        ctx.status(200);
        ctx.contentType("application/json");
        ctx.result(Json.writeBytes(root));
        return null;
    }

    private HttpResponse<InputStream> send(UpstreamInstance target, String method, String requestUri,
                                           Context ctx, byte[] requestBody, String upstreamToken)
            throws IOException, InterruptedException {
        String targetUri = requestUri.startsWith("/") ? requestUri : "/" + requestUri;
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target.baseUrl() + targetUri))
                .timeout(requestTimeout)
                .header("User-Agent", AppConfig.NAME + "/" + AppConfig.VERSION);

        String accept = ctx.header("Accept");
        builder.header("Accept", accept == null || accept.isBlank() ? "application/json" : accept);
        String language = ctx.header("Accept-Language");
        if (language != null && !language.isBlank()) {
            builder.header("Accept-Language", language);
        }
        if (requestBody.length > 0) {
            String contentType = ctx.header("Content-Type");
            if (contentType != null && !contentType.isBlank()) {
                builder.header("Content-Type", contentType);
            }
        }
        // Only the profile's linked upstream token is sent. The caller's Subdriver bearer token never leaves this server.
        if (upstreamToken != null && !upstreamToken.isBlank()) {
            builder.header("Authorization", "Bearer " + upstreamToken);
        }

        builder.method(method, requestBody.length == 0
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(requestBody));

        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private void relay(Context ctx, HttpResponse<InputStream> response,
                       ProfileService.ProxyProfile proxyProfile, String directVideoId,
                       boolean intercept, boolean interceptDirect) {
        int status = response.statusCode();

        // Redirects and 4xx responses from the chosen instance pass through unchanged.
        if (status < 200 || status >= 300 || !intercept) {
            copyResponseHeaders(ctx, response);
            ctx.status(status);
            ctx.result(response.body());
            return;
        }

        byte[] original;
        try (InputStream body = response.body()) {
            original = body.readAllBytes();
        } catch (IOException e) {
            throw new ApiException(502, "UPSTREAM_READ_FAILED", "Could not read the upstream response.");
        }

        JsonNode root;
        try {
            root = Json.readTree(original);
            if (root == null || root.isMissingNode()) {
                throw new IOException("Empty JSON body.");
            }
        } catch (IOException e) {
            throw new ApiException(502, "UPSTREAM_INVALID_JSON",
                    "The upstream response is not valid JSON, so content policy could not be applied.");
        }

        if (interceptDirect) {
            if (!root.isObject()) {
                throw new ApiException(502, "UPSTREAM_INVALID_JSON",
                        "The upstream stream response is not a JSON object, so content policy could not be applied.");
            }
            AgeRatingFilter.Decision decision = ageRatingFilter.inspectVideo(root, proxyProfile.policy());
            if (!decision.allowed()) {
                writeAgeBlocked(ctx, directVideoId, proxyProfile, decision);
                return;
            }
            int removed = filterCollections(root, proxyProfile, watchedIds(proxyProfile));
            copyResponseHeaders(ctx, response);
            ctx.status(status);
            if (removed > 0) {
                ctx.header("X-Subdriver-Filtered", Integer.toString(removed));
                ctx.result(Json.writeBytes(root));
            } else {
                ctx.result(original);
            }
            return;
        }

        int removed = filterCollections(root, proxyProfile, watchedIds(proxyProfile));
        copyResponseHeaders(ctx, response);
        ctx.status(status);
        if (removed > 0) {
            ctx.header("X-Subdriver-Filtered", Integer.toString(removed));
            ctx.result(Json.writeBytes(root));
            if (log.isDebugEnabled()) {
                log.debug("Filtered {} item(s) from {} for profile {}.", removed, ctx.path(), proxyProfile.profile().id());
            }
        } else {
            ctx.result(original);
        }
    }

    private Set<String> watchedIds(ProfileService.ProxyProfile proxyProfile) {
        if (!proxyProfile.qol().hideWatched()) {
            return Set.of();
        }
        return progressRepository.findWatchedVideoIds(proxyProfile.profile().id());
    }

    /** Removes blocked or hidden items from every known collection array in the tree. */
    private int filterCollections(JsonNode node, ProfileService.ProxyProfile proxyProfile, Set<String> watchedIds) {
        if (node == null) {
            return 0;
        }
        if (node.isArray()) {
            return filterArray((ArrayNode) node, proxyProfile, watchedIds);
        }
        if (!node.isObject()) {
            return 0;
        }
        int removed = 0;
        List<String> fieldNames = new ArrayList<>();
        node.fieldNames().forEachRemaining(fieldNames::add);
        for (String fieldName : fieldNames) {
            JsonNode child = node.get(fieldName);
            if (child == null) {
                continue;
            }
            if (child.isArray() && COLLECTION_FIELDS.contains(fieldName)) {
                removed += filterArray((ArrayNode) child, proxyProfile, watchedIds);
            } else if (child.isObject()) {
                removed += filterCollections(child, proxyProfile, watchedIds);
            }
        }
        return removed;
    }

    private int filterArray(ArrayNode array, ProfileService.ProxyProfile proxyProfile, Set<String> watchedIds) {
        int removed = 0;
        int index = 0;
        while (index < array.size()) {
            JsonNode item = array.get(index);
            boolean hide = false;
            if (isVideoItem(item)) {
                if (!ageRatingFilter.inspectVideo(item, proxyProfile.policy()).allowed()) {
                    hide = true;
                } else if (qolFilter.shouldHide(item, proxyProfile.qol(), watchedIds)) {
                    hide = true;
                }
            } else if (isChannelItem(item)) {
                hide = !ageRatingFilter.inspectChannel(item, proxyProfile.policy()).allowed();
            }
            if (hide) {
                array.remove(index);
                removed++;
            } else {
                index++;
            }
        }
        return removed;
    }

    private void writeAgeBlocked(Context ctx, String videoId, ProfileService.ProxyProfile proxyProfile,
                                 AgeRatingFilter.Decision decision) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "AGE_RESTRICTED");
        body.put("message", "This video is not allowed for profile '" + proxyProfile.profile().name() + "'.");
        body.put("videoId", videoId);
        body.put("profileId", proxyProfile.profile().id());
        body.put("ageTier", proxyProfile.policy().ageTier().name());
        body.put("rule", decision.rule());
        body.put("reason", decision.reason());
        ctx.header("Cache-Control", "no-store");
        ctx.status(403);
        ctx.contentType("application/json");
        ctx.result(Json.write(body));
    }

    private static void copyResponseHeaders(Context ctx, HttpResponse<?> response) {
        response.headers().map().forEach((name, values) -> {
            if (PASSTHROUGH_RESPONSE_HEADERS.contains(name.toLowerCase(Locale.ROOT)) && !values.isEmpty()) {
                ctx.header(name, String.join(", ", values));
            }
        });
    }

    private static byte[] readRequestBody(Context ctx, String method) {
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
            return new byte[0];
        }
        byte[] body = ctx.bodyAsBytes();
        return body == null ? new byte[0] : body;
    }

    private static String rawRequestUri(Context ctx) {
        String uri = ctx.req().getRequestURI();
        if (uri == null || uri.isBlank()) {
            uri = ctx.path();
        }
        // Servlet getRequestURI() has no query string. getQueryString() keeps the original encoding.
        String query = ctx.req().getQueryString();
        if (query == null) {
            query = ctx.queryString();
        }
        if (query != null && !query.isEmpty()) {
            uri = uri + "?" + query;
        }
        return uri.startsWith("/") ? uri : "/" + uri;
    }

    private static boolean isManagementPath(String path) {
        return path.equals("/admin") || path.startsWith("/admin/")
                || path.equals("/subdriver") || path.startsWith("/subdriver/");
    }

    private static String directVideoId(String path) {
        Matcher matcher = DIRECT_STREAM.matcher(path);
        if (!matcher.matches()) {
            return null;
        }
        String raw = matcher.group(1);
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return raw;
        }
    }

    private static boolean isCollectionPath(String path) {
        // RSS feeds are XML and comment pages hold no filterable video items.
        if (path.equals("/feed/rss") || path.equals("/feed/unauthenticated/rss")
                || path.startsWith("/rss/") || path.startsWith("/nextpage/comments/")) {
            return false;
        }
        return path.equals("/search")
                || path.equals("/feed") || path.startsWith("/feed/")
                || path.startsWith("/channel/")
                || path.startsWith("/c/")
                || path.startsWith("/user/")
                || path.startsWith("/@/")
                || path.equals("/channels/tabs")
                || path.equals("/trending")
                || path.startsWith("/playlists/")
                || path.startsWith("/nextpage/")
                || path.equals("/subscriptions") || path.startsWith("/subscriptions/");
    }

    private static boolean hasQolWork(com.subdriver.model.QolSettings qol) {
        return qol.hideShorts() || qol.hideLivestreams() || qol.hideWatched();
    }

    private static boolean isVideoItem(JsonNode item) {
        if (item == null || !item.isObject()) {
            return false;
        }
        String type = VideoMetadata.lower(VideoMetadata.text(item, "type"));
        if ("stream".equals(type) || "video".equals(type) || "livestream".equals(type) || "live".equals(type)) {
            return true;
        }
        if ("channel".equals(type) || "playlist".equals(type)) {
            return false;
        }
        String url = VideoMetadata.lower(VideoMetadata.text(item, "url"));
        if (url == null) {
            return item.hasNonNull("videoId");
        }
        return url.contains("/watch") || url.contains("/shorts/") || url.contains("/live/")
                || item.hasNonNull("videoId");
    }

    private static boolean isChannelItem(JsonNode item) {
        if (item == null || !item.isObject()) {
            return false;
        }
        String type = VideoMetadata.lower(VideoMetadata.text(item, "type"));
        if ("channel".equals(type)) {
            return true;
        }
        if (type != null && !type.isBlank()) {
            return false;
        }
        String url = VideoMetadata.lower(VideoMetadata.text(item, "url"));
        if (url == null || url.contains("/watch") || url.contains("/playlist") || url.contains("list=")) {
            return false;
        }
        return url.startsWith("/channel/") || url.startsWith("/c/") || url.startsWith("/user/")
                || url.startsWith("/@") || url.contains("youtube.com/channel/")
                || url.contains("youtube.com/@") || url.contains("youtube.com/c/");
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // Nothing useful can be done with a failed close on a discarded retry response.
        }
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        String text = e.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
        return text.length() <= 200 ? text : text.substring(0, 200);
    }
}
