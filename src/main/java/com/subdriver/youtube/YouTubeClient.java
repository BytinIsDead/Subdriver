package com.subdriver.youtube;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.subdriver.service.VideoMetadata;
import com.subdriver.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Custom YouTube client for video and stream data. It calls YouTube's InnerTube endpoints
 * (player and next) and maps the reply to Piped's JSON shapes. It does not scrape HTML pages
 * and does not use an API key. Piped stays the source for search, feeds, channels, playlists,
 * comments, and the other routes.
 *
 * <p>To stay closer to a normal client and avoid rate limits, the client opens one browser-like
 * home page session (cookies, visitor data, region), sends realistic headers, remembers the
 * client that last
 * worked, pauses between requests, cools down a client after a 429, 403, or bot check, checks
 * that a stream URL answers before it goes to a player, and caches video replies for a short
 * time.</p>
 */
public final class YouTubeClient {
    private static final Logger log = LoggerFactory.getLogger(YouTubeClient.class);
    private static final String PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
    private static final String NEXT_URL = "https://www.youtube.com/youtubei/v1/next?prettyPrint=false";
    private static final String HOMEPAGE_URL = "https://www.youtube.com/";
    private static final String HOMEPAGE_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final Pattern VIDEO_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern CODECS = Pattern.compile("codecs=\"([^\"]+)\"");
    private static final Pattern VISITOR_DATA = Pattern.compile("\"visitorData\":\"([^\"]+)\"");
    private static final Pattern REGION = Pattern.compile("\"[Gg][Ll]\":\"([A-Z]{2})\"");
    private static final long MIN_REQUEST_GAP_NANOS = Duration.ofMillis(250).toNanos();
    private static final long CACHE_TTL_MILLIS = Duration.ofMinutes(2).toMillis();
    private static final int CACHE_MAX_ENTRIES = 200;
    private static final long SESSION_TTL_NANOS = Duration.ofHours(6).toNanos();
    private static final long SESSION_RETRY_NANOS = Duration.ofSeconds(60).toNanos();
    private static final long COOLDOWN_BASE_MILLIS = 60_000L;
    private static final long COOLDOWN_MAX_MILLIS = 15 * 60_000L;

    private record Client(int clientId, String clientName, String clientVersion, String userAgent, ObjectNode fields) {
    }

    // Device clients that return stream URLs a player can open without a PO token. VISIONOS is
    // tried first; the others cover videos it cannot serve, such as videos made for kids.
    // Browser clients are not used: their stream URLs need a PO token and give 403 errors.
    private static final Client VISIONOS = client(
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            "VISIONOS", 101, "1.02", fields -> {
                fields.put("deviceMake", "Apple");
                fields.put("deviceModel", "RealityDevice17,1");
                fields.put("osName", "visionOS");
                fields.put("osVersion", "26.5.23O471");
            });
    private static final Client ANDROID = client(
            "com.google.android.youtube/20.10.38 (Linux; U; Android 14; en_US) gzip",
            "ANDROID", 3, "20.10.38", fields -> {
                fields.put("androidSdkVersion", 34);
                fields.put("osName", "Android");
                fields.put("osVersion", "14");
            });
    private static final Client ANDROID_VR = client(
            "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12; GB) gzip",
            "ANDROID_VR", 28, "1.60.19", fields -> {
                fields.put("androidSdkVersion", 32);
                fields.put("osName", "Android");
                fields.put("osVersion", "12");
                fields.put("deviceMake", "Oculus");
                fields.put("deviceModel", "Quest 3");
            });
    private static final Client IOS = client(
            "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 17_4 like Mac OS X;)",
            "IOS", 5, "20.10.4", fields -> {
                fields.put("deviceMake", "Apple");
                fields.put("deviceModel", "iPhone16,2");
                fields.put("osName", "iPhone");
                fields.put("osVersion", "17.4.0.21E219");
            });
    private static final Client IOS_PRODUCER = client(
            "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            "IOS_PRODUCER", 92, "0.147.945", fields -> {
                fields.put("deviceMake", "Apple");
                fields.put("deviceModel", "iPhone16,2");
                fields.put("osName", "iPhone");
                fields.put("osVersion", "18.3.2.22D82");
            });

    private final HttpClient http;
    private final Duration timeout;
    private final String playerUrl;
    private final String nextUrl;
    private final String homepageUrl;
    private final List<Client> clients;
    private final long[] cooldownUntil;
    private final int[] rateLimitHits;
    private final Map<String, String> cookies = new ConcurrentHashMap<>();
    private final Map<String, CacheEntry> cache = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                    return size() > CACHE_MAX_ENTRIES;
                }
            });

    private volatile int preferredClient;
    private volatile String visitorData = "";
    private volatile String region = defaultRegion();
    private volatile long sessionFetchedNanos;
    private long lastRequestNanos;

    public YouTubeClient(HttpClient http, Duration timeout) {
        this(http, timeout, PLAYER_URL, NEXT_URL, HOMEPAGE_URL);
    }

    /** Alternate endpoints for tests or a local endpoint mirror. A null homepage skips the session fetch. */
    public YouTubeClient(HttpClient http, Duration timeout, String playerUrl, String nextUrl) {
        this(http, timeout, playerUrl, nextUrl, null);
    }

    /** Package-private for tests: supplies all endpoints, including the home page session. */
    YouTubeClient(HttpClient http, Duration timeout, String playerUrl, String nextUrl, String homepageUrl) {
        this.http = http;
        this.timeout = timeout;
        this.playerUrl = playerUrl;
        this.nextUrl = nextUrl;
        this.homepageUrl = homepageUrl;
        this.clients = List.of(VISIONOS, ANDROID_VR, ANDROID, IOS, IOS_PRODUCER);
        this.cooldownUntil = new long[clients.size()];
        this.rateLimitHits = new int[clients.size()];
    }

    /**
     * Returns a Piped-shaped {@code /streams/{videoId}} object built from YouTube's player reply.
     * Age-gated videos come back with {@code restricted: true} and no streams so the profile age
     * policy can decide. Related videos come from YouTube's next endpoint when it answers.
     */
    public ObjectNode fetchVideo(String id) {
        if (id == null || !VIDEO_ID.matcher(id).matches()) {
            throw new YouTubeException(404, "This video ID is not valid.");
        }
        CacheEntry cached = cache.get(id);
        if (cached != null) {
            if (cached.expiresAt() > System.currentTimeMillis()) {
                return cached.node().deepCopy();
            }
            cache.remove(id, cached);
        }
        ensureSession();
        ObjectNode result = fetchVideoUncached(id);
        cache.put(id, new CacheEntry(result.deepCopy(), System.currentTimeMillis() + CACHE_TTL_MILLIS));
        return result;
    }

    private ObjectNode fetchVideoUncached(String id) {
        ObjectNode stream = fetchPlayerFromClients(id);
        ArrayNode related = fetchRelated(id);
        if (related != null) {
            stream.set("relatedStreams", related);
        }
        return stream;
    }

    /**
     * Asks the InnerTube clients for the player reply and returns a Piped-shaped stream object
     * without related videos. Throws when no client gives a usable reply.
     */
    private ObjectNode fetchPlayerFromClients(String id) {
        ObjectNode restricted = null;
        boolean notFound = false;
        boolean rateLimited = false;
        String lastFailure = "YouTube did not answer.";
        int count = clients.size();
        int start = preferredClient;
        for (int step = 0; step < count; step++) {
            int index = (start + step) % count;
            long now = System.currentTimeMillis();
            if (cooldownUntil[index] > now) {
                rateLimited = true;
                continue;
            }
            Client client = clients.get(index);
            ObjectNode body = baseBody(client);
            body.put("videoId", id);
            body.put("contentCheckOk", true);
            body.put("racyCheckOk", true);
            Reply reply;
            try {
                reply = post(client, playerUrl, body);
            } catch (IOException e) {
                lastFailure = "YouTube player request failed.";
                continue;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new YouTubeException(502, "YouTube player request was interrupted.");
            }
            if (reply.status() == 429 || reply.status() == 403) {
                markCooldown(index, reply.status());
                rateLimited = true;
                lastFailure = "YouTube is rate limiting requests.";
                continue;
            }
            JsonNode root = reply.node();
            if (root == null) {
                lastFailure = "YouTube player returned an unexpected reply.";
                continue;
            }
            JsonNode playability = root.path("playabilityStatus");
            String status = playability.path("status").asText("");
            String reason = playability.path("reason").asText("");
            if ("OK".equals(status)) {
                ObjectNode stream = buildStream(id, root, false);
                if (!streamsPlayable(client, stream)) {
                    lastFailure = "YouTube returned streams that do not play.";
                    continue;
                }
                preferredClient = index;
                rateLimitHits[index] = 0;
                cooldownUntil[index] = 0;
                return stream;
            }
            if (isRateLimit(status, reason)) {
                markCooldown(index, reply.status());
                rateLimited = true;
                lastFailure = "YouTube is rate limiting requests.";
                continue;
            }
            if (isAgeGated(status, reason)) {
                if (restricted == null) {
                    restricted = buildStream(id, root, true);
                }
                lastFailure = "YouTube requires sign-in for this age-restricted video.";
                continue;
            }
            if (isNotFound(status, reason)) {
                notFound = true;
                lastFailure = "YouTube says this video is not available.";
                continue;
            }
            lastFailure = reason.isBlank() ? "YouTube status " + status + "." : reason;
        }
        if (restricted != null) {
            return restricted;
        }
        if (notFound) {
            throw new YouTubeException(404, "YouTube says this video is not available.");
        }
        if (rateLimited) {
            throw new YouTubeException(502, "YouTube is rate limiting requests. Try again in " + retryAfterSeconds() + " seconds.");
        }
        throw new YouTubeException(502, lastFailure);
    }

    /**
     * Opens a browser-like home page session once per process window. Cookies, visitor data, and
     * the server's region (gl) come from the reply. Failures are ignored so video requests still
     * run with the default client settings.
     */
    private synchronized void ensureSession() {
        if (homepageUrl == null || homepageUrl.isBlank()) {
            return;
        }
        long now = System.nanoTime();
        if (sessionFetchedNanos != 0) {
            long age = now - sessionFetchedNanos;
            boolean haveVisitor = !visitorData.isEmpty();
            if (haveVisitor ? age < SESSION_TTL_NANOS : age < SESSION_RETRY_NANOS) {
                return;
            }
        }
        sessionFetchedNanos = now;
        try {
            URI uri = URI.create(homepageUrl);
            for (int hop = 0; hop < 3 && uri != null; hop++) {
                HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                        .timeout(timeout)
                        .header("User-Agent", HOMEPAGE_USER_AGENT)
                        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
                        .header("Accept-Language", "en-US,en;q=0.9")
                        .header("Upgrade-Insecure-Requests", "1")
                        .header("Sec-Fetch-Dest", "document")
                        .header("Sec-Fetch-Mode", "navigate")
                        .header("Sec-Fetch-Site", "none")
                        .header("Sec-Fetch-User", "?1")
                        .header("sec-ch-ua", "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\"")
                        .header("sec-ch-ua-mobile", "?0")
                        .header("sec-ch-ua-platform", "\"Windows\"");
                String cookie = cookieHeader();
                if (!cookie.isEmpty()) {
                    builder.header("Cookie", cookie);
                }
                pace();
                HttpResponse<String> response = http.send(builder.GET().build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                captureCookies(response);
                int status = response.statusCode();
                if (status >= 300 && status < 400) {
                    String location = response.headers().firstValue("Location").orElse(null);
                    uri = location == null ? null : uri.resolve(location);
                    continue;
                }
                if (status < 200 || status >= 300) {
                    return;
                }
                String html = response.body();
                if (html == null) {
                    return;
                }
                Matcher visitor = VISITOR_DATA.matcher(html);
                if (visitor.find()) {
                    visitorData = visitor.group(1);
                }
                Matcher regionMatcher = REGION.matcher(html);
                if (regionMatcher.find()) {
                    region = regionMatcher.group(1);
                }
                return;
            }
        } catch (IOException e) {
            // Keep the default client settings.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Related videos come from ANDROID_VR, whose next reply is small and uses compactVideoRenderer.
     * The ANDROID and IOS next replies are very large and use other renderer shapes.
     */
    private ArrayNode fetchRelated(String id) {
        ObjectNode body = baseBody(ANDROID_VR);
        body.put("videoId", id);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);
        JsonNode root;
        try {
            Reply reply = post(ANDROID_VR, nextUrl, body);
            if (reply.status() == 429 || reply.status() == 403) {
                return null;
            }
            root = reply.node();
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (root == null) {
            return null;
        }
        return relatedFromRoot(root);
    }

    private static ArrayNode relatedFromRoot(JsonNode root) {
        ArrayNode related = Json.MAPPER.createArrayNode();
        List<JsonNode> renderers = new ArrayList<>();
        collectRenderers(root, "compactVideoRenderer", renderers);
        for (JsonNode renderer : renderers) {
            ObjectNode item = toRelatedItem(renderer);
            if (item != null) {
                related.add(item);
            }
        }
        return related;
    }

    private static void collectRenderers(JsonNode node, String key, List<JsonNode> out) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            JsonNode value = node.get(key);
            if (value != null && value.isObject()) {
                out.add(value);
            }
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                collectRenderers(entry.getValue(), key, out);
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                collectRenderers(child, key, out);
            }
        }
    }

    private static ObjectNode toRelatedItem(JsonNode renderer) {
        String videoId = VideoMetadata.text(renderer, "videoId");
        if (videoId == null || !VIDEO_ID.matcher(videoId).matches()) {
            return null;
        }
        ObjectNode item = Json.MAPPER.createObjectNode();
        item.put("url", "/watch?v=" + videoId);
        item.put("type", "stream");
        item.put("title", runsText(renderer.path("title")));
        item.put("thumbnail", largestThumbnail(renderer.path("thumbnail").path("thumbnails")));
        JsonNode byline = renderer.path("shortBylineText");
        if (!byline.path("runs").isArray() || byline.path("runs").isEmpty()) {
            byline = renderer.path("longBylineText");
        }
        String uploaderName = runsText(byline);
        JsonNode bylineRun = byline.path("runs").path(0);
        String channelId = bylineRun.path("navigationEndpoint").path("browseEndpoint").path("browseId").asText("");
        item.put("uploaderName", uploaderName);
        item.put("uploaderUrl", channelId.isEmpty() ? "" : "/channel/" + channelId);
        item.put("uploaderAvatar", largestThumbnail(renderer.path("channelThumbnail").path("thumbnails")));
        String published = simpleOrRunsText(renderer.path("publishedTimeText"));
        if (published == null) {
            item.putNull("uploadedDate");
        } else {
            item.put("uploadedDate", published);
        }
        item.putNull("shortDescription");
        item.put("duration", parseClockSeconds(simpleOrRunsText(renderer.path("lengthText"))));
        item.put("views", parseCount(simpleOrRunsText(renderer.path("viewCountText"))));
        item.put("uploaded", 0L);
        item.put("uploaderVerified", hasVerifiedBadge(renderer));
        item.put("isShort", false);
        return item;
    }

    private static String runsText(JsonNode node) {
        JsonNode runs = node.path("runs");
        if (runs.isArray() && !runs.isEmpty()) {
            StringBuilder text = new StringBuilder();
            for (JsonNode run : runs) {
                String part = run.path("text").asText("");
                if (!part.isEmpty()) {
                    if (text.length() > 0) {
                        text.append(' ');
                    }
                    text.append(part);
                }
            }
            return text.toString();
        }
        return node.path("simpleText").asText("");
    }

    private static String simpleOrRunsText(JsonNode node) {
        String simple = node.path("simpleText").asText("");
        if (!simple.isBlank()) {
            return simple;
        }
        String runs = runsText(node);
        return runs.isBlank() ? null : runs;
    }

    private static String largestThumbnail(JsonNode thumbnails) {
        if (!thumbnails.isArray() || thumbnails.isEmpty()) {
            return null;
        }
        JsonNode last = thumbnails.get(thumbnails.size() - 1);
        return VideoMetadata.text(last, "url");
    }

    private static boolean hasVerifiedBadge(JsonNode renderer) {
        JsonNode badges = renderer.path("ownerBadges");
        if (!badges.isArray()) {
            return false;
        }
        for (JsonNode badge : badges) {
            String type = badge.path("metadataBadgeRenderer").path("icon").path("iconType").asText("");
            if (type.contains("VERIFIED") || type.equals("CHECK_CIRCLE_THICK")
                    || type.equals("OFFICIAL_ARTIST_BADGE")) {
                return true;
            }
        }
        return false;
    }

    private ObjectNode buildStream(String id, JsonNode root, boolean restricted) {
        JsonNode details = root.path("videoDetails");
        ObjectNode out = Json.MAPPER.createObjectNode();
        out.put("videoId", id);
        out.put("title", VideoMetadata.text(details, "title") == null ? "" : VideoMetadata.text(details, "title"));
        String description = VideoMetadata.text(details, "shortDescription");
        out.put("description", description == null ? "" : description);

        String channelId = VideoMetadata.text(details, "channelId");
        out.put("uploader", VideoMetadata.text(details, "author") == null ? "" : VideoMetadata.text(details, "author"));
        out.put("uploaderUrl", channelId == null ? "" : "/channel/" + channelId);
        out.put("uploaderId", channelId == null ? "" : channelId);
        out.putNull("uploaderAvatar");
        out.put("uploaderVerified", false);

        String thumbnail = largestThumbnail(details.path("thumbnail").path("thumbnails"));
        out.put("thumbnailUrl", thumbnail != null ? thumbnail : "https://i.ytimg.com/vi/" + id + "/hqdefault.jpg");

        long duration = parseLong(VideoMetadata.text(details, "lengthSeconds"));
        out.put("duration", duration);
        out.put("views", parseLong(VideoMetadata.text(details, "viewCount")));
        boolean live = VideoMetadata.bool(details, "isLiveContent", "isLiveNow");
        out.put("livestream", live);

        JsonNode micro = root.path("microformat").path("playerMicroformatRenderer");
        String publishDate = VideoMetadata.text(micro, "publishDate", "uploadDate");
        if (publishDate != null) {
            out.put("uploadDate", publishDate);
            Long uploaded = parseUploadedMillis(publishDate);
            if (uploaded != null) {
                out.put("uploaded", uploaded);
            }
        }
        String category = VideoMetadata.text(micro, "category");
        if (category != null) {
            out.put("category", category);
        }

        ArrayNode tags = out.putArray("tags");
        JsonNode keywords = details.get("keywords");
        if (keywords != null && keywords.isArray()) {
            for (JsonNode keyword : keywords) {
                if (keyword.isTextual()) {
                    tags.add(keyword.asText());
                }
            }
        }

        out.put("restricted", restricted);
        ArrayNode audioStreams = out.putArray("audioStreams");
        ArrayNode videoStreams = out.putArray("videoStreams");
        JsonNode streamingData = root.path("streamingData");
        String hls = VideoMetadata.text(streamingData, "hlsManifestUrl");
        if (hls != null) {
            out.put("hls", hls);
        }

        // Adaptive formats are separate video-only and audio-only streams.
        JsonNode adaptive = streamingData.path("adaptiveFormats");
        if (adaptive.isArray()) {
            for (JsonNode format : adaptive) {
                addFormat(format, audioStreams, videoStreams, true);
            }
        }
        // Progressive formats carry video and audio in one file.
        JsonNode progressive = streamingData.path("formats");
        if (progressive.isArray()) {
            for (JsonNode format : progressive) {
                addFormat(format, audioStreams, videoStreams, false);
            }
        }

        out.putArray("subtitles");
        out.putArray("relatedStreams");
        return out;
    }

    private static void addFormat(JsonNode format, ArrayNode audioStreams, ArrayNode videoStreams, boolean adaptive) {
        String url = VideoMetadata.text(format, "url");
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
            return;
        }
        String mimeType = VideoMetadata.text(format, "mimeType");
        if (mimeType == null) {
            return;
        }
        String lowerMime = mimeType.toLowerCase(Locale.ROOT);
        boolean audio = lowerMime.startsWith("audio/");
        boolean video = lowerMime.startsWith("video/");
        if (!audio && !video) {
            return;
        }
        if (url.contains("storyboard")) {
            return;
        }
        ObjectNode stream = Json.MAPPER.createObjectNode();
        stream.put("itag", format.path("itag").asInt(0));
        stream.put("url", url);
        stream.put("format", lowerMime.contains("webm") ? "WEBM" : "MP4");
        stream.put("mimeType", mimeType);
        Matcher codecs = CODECS.matcher(mimeType);
        if (codecs.find()) {
            stream.put("codec", codecs.group(1));
        }
        stream.put("bitrate", format.path("bitrate").asInt(0));
        stream.put("contentLength", parseLong(VideoMetadata.text(format, "contentLength")));
        stream.put("initStart", rangeValue(format.path("initRange"), "start"));
        stream.put("initEnd", rangeValue(format.path("initRange"), "end"));
        stream.put("indexStart", rangeValue(format.path("indexRange"), "start"));
        stream.put("indexEnd", rangeValue(format.path("indexRange"), "end"));
        stream.put("width", format.path("width").asInt(0));
        stream.put("height", format.path("height").asInt(0));
        stream.put("fps", format.path("fps").asInt(0));

        if (audio) {
            stream.put("quality", VideoMetadata.text(format, "audioQuality", "quality"));
            stream.put("videoOnly", false);
            audioStreams.add(stream);
            return;
        }
        stream.put("quality", VideoMetadata.text(format, "qualityLabel", "quality"));
        stream.put("videoOnly", adaptive);
        videoStreams.add(stream);
    }

    private static int rangeValue(JsonNode range, String field) {
        if (range == null || range.isMissingNode()) {
            return 0;
        }
        try {
            return Integer.parseInt(range.path(field).asText("0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private ObjectNode baseBody(Client client) {
        ObjectNode body = Json.MAPPER.createObjectNode();
        ObjectNode context = body.putObject("context");
        ObjectNode node = client.fields().deepCopy();
        node.put("hl", "en");
        node.put("gl", region);
        String visitor = visitorData;
        if (visitor != null && !visitor.isEmpty()) {
            node.put("visitorData", visitor);
        }
        context.set("client", node);
        return body;
    }

    private Reply post(Client client, String url, ObjectNode body) throws IOException, InterruptedException {
        pace();
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("User-Agent", client.userAgent())
                .header("X-Youtube-Client-Name", Integer.toString(client.clientId()))
                .header("X-Youtube-Client-Version", client.clientVersion())
                .header("Accept", "application/json")
                .header("X-Goog-Api-Format-Version", "1")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8));
        String visitor = visitorData;
        if (visitor != null && !visitor.isEmpty()) {
            builder.header("X-Goog-Visitor-Id", visitor);
        }
        String cookie = cookieHeader();
        if (!cookie.isEmpty()) {
            builder.header("Cookie", cookie);
        }
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            return new Reply(status, null);
        }
        JsonNode node = Json.MAPPER.readTree(response.body());
        return new Reply(status, node != null && node.isObject() ? node : null);
    }

    private void captureCookies(HttpResponse<?> response) {
        for (String value : response.headers().allValues("Set-Cookie")) {
            int semicolon = value.indexOf(';');
            String pair = semicolon >= 0 ? value.substring(0, semicolon) : value;
            int equals = pair.indexOf('=');
            if (equals <= 0) {
                continue;
            }
            String name = pair.substring(0, equals).trim();
            String cookieValue = pair.substring(equals + 1).trim();
            if (name.isEmpty() || cookieValue.isEmpty() || cookieValue.equals("deleted")) {
                cookies.remove(name);
            } else {
                cookies.put(name, cookieValue);
            }
        }
    }

    private String cookieHeader() {
        StringBuilder header = new StringBuilder();
        for (Map.Entry<String, String> entry : cookies.entrySet()) {
            if (header.length() > 0) {
                header.append("; ");
            }
            header.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return header.toString();
    }

    private static String defaultRegion() {
        String country = Locale.getDefault().getCountry();
        return country != null && country.matches("[A-Z]{2}") ? country : "US";
    }

    /**
     * Checks that the first stream URL answers on YouTube's CDN before a player gets it. A URL
     * from a client that YouTube wants a PO token for returns HTTP 403 here, so the next client
     * is tried instead. A 2xx reply is data and a 3xx reply is a redirect to a stream host.
     */
    private boolean streamsPlayable(Client client, ObjectNode stream) {
        String url = firstStreamUrl(stream);
        if (url == null) {
            return false;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(timeout)
                    .header("User-Agent", client.userAgent())
                    .header("Range", "bytes=0-0")
                    .GET()
                    .build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                int status = response.statusCode();
                return status >= 200 && status < 400;
            }
        } catch (IOException e) {
            // The probe could not reach the CDN. Let the player try the URL itself.
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String firstStreamUrl(ObjectNode stream) {
        for (String field : List.of("audioStreams", "videoStreams")) {
            JsonNode array = stream.get(field);
            if (array != null && array.isArray() && !array.isEmpty()) {
                String url = VideoMetadata.text(array.get(0), "url");
                if (url != null && !url.isBlank()) {
                    return url;
                }
            }
        }
        String hls = VideoMetadata.text(stream, "hls");
        return hls == null || hls.isBlank() ? null : hls;
    }

    /** Keeps a minimum gap between YouTube requests so bursts look less like a bot. */
    private synchronized void pace() {
        long now = System.nanoTime();
        long wait = lastRequestNanos + MIN_REQUEST_GAP_NANOS - now;
        if (wait > 0) {
            try {
                Thread.sleep(wait / 1_000_000L, (int) (wait % 1_000_000L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            now = System.nanoTime();
        }
        lastRequestNanos = now;
    }

    private void markCooldown(int index, int status) {
        int hits = Math.min(rateLimitHits[index] + 1, 5);
        rateLimitHits[index] = hits;
        long millis = Math.min(COOLDOWN_MAX_MILLIS, COOLDOWN_BASE_MILLIS << (hits - 1));
        if (status == 403) {
            millis = Math.max(millis, COOLDOWN_BASE_MILLIS);
        }
        cooldownUntil[index] = System.currentTimeMillis() + millis;
    }

    private long retryAfterSeconds() {
        long now = System.currentTimeMillis();
        long earliest = Long.MAX_VALUE;
        for (long until : cooldownUntil) {
            if (until > now) {
                earliest = Math.min(earliest, until);
            }
        }
        if (earliest == Long.MAX_VALUE) {
            return 60;
        }
        return Math.max(1, (earliest - now + 999) / 1000);
    }

    private static boolean isRateLimit(String status, String reason) {
        String lower = reason.toLowerCase(Locale.ROOT);
        return lower.contains("not a bot") || lower.contains("too many requests")
                || lower.contains("rate limit") || lower.contains("sign in to confirm you’re not a bot")
                || lower.contains("try again later");
    }

    private static boolean isAgeGated(String status, String reason) {
        String lower = reason.toLowerCase(Locale.ROOT);
        if (status.equals("AGE_CHECK_REQUIRED")) {
            return true;
        }
        if (!status.equals("LOGIN_REQUIRED") && !status.equals("UNPLAYABLE") && !status.equals("ERROR")) {
            return false;
        }
        if (lower.contains("not a bot") || lower.contains("too many requests")) {
            return false;
        }
        return lower.contains("age") || lower.contains("birth") || lower.contains("sign in to confirm your age");
    }

    private static boolean isNotFound(String status, String reason) {
        if (!"ERROR".equals(status)) {
            return false;
        }
        String lower = reason.toLowerCase(Locale.ROOT);
        return lower.contains("unavailable") || lower.contains("not available") || lower.contains("private video")
                || lower.contains("has been removed") || lower.contains("does not exist")
                || lower.contains("copyright");
    }

    private static long parseLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static long parseCount(String raw) {
        if (raw == null) {
            return 0L;
        }
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static long parseClockSeconds(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        String[] parts = raw.trim().split(":");
        long seconds = 0L;
        try {
            for (String part : parts) {
                seconds = seconds * 60 + Long.parseLong(part);
            }
        } catch (NumberFormatException e) {
            return 0L;
        }
        return seconds;
    }

    private static Long parseUploadedMillis(String publishDate) {
        try {
            return Instant.parse(publishDate).toEpochMilli();
        } catch (RuntimeException ignored) {
            // Try a date-only value next.
        }
        try {
            return Instant.parse(publishDate + "T00:00:00Z").toEpochMilli();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Client client(String userAgent, String clientName, int clientId, String clientVersion,
                                 java.util.function.Consumer<ObjectNode> extra) {
        ObjectNode fields = Json.MAPPER.createObjectNode();
        fields.put("clientName", clientName);
        fields.put("clientVersion", clientVersion);
        extra.accept(fields);
        return new Client(clientId, clientName, clientVersion, userAgent, fields);
    }

    private record Reply(int status, JsonNode node) {
    }

    private record CacheEntry(ObjectNode node, long expiresAt) {
    }

    /** Error from the custom YouTube parser. Status is 404 for a missing video, else 502. */
    public static final class YouTubeException extends RuntimeException {
        private final int status;

        public YouTubeException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
