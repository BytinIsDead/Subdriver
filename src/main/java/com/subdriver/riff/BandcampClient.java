package com.subdriver.riff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.subdriver.service.VideoMetadata;
import com.subdriver.util.Json;
import com.subdriver.web.ApiException;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bandcamp has no public catalog API. This reader uses the unauthenticated autocomplete
 * endpoint that bandcamp.com serves to its own pages, and the data-tralbum block on public
 * track pages. Page formats can change without notice.
 */
public final class BandcampClient {
    private static final String SEARCH_URL = "https://bandcamp.com/api/bcsearch_public_api/1/autocomplete_elastic";
    private static final Pattern TRALBUM = Pattern.compile("data-tralbum=\"([^\"]+)\"");
    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(?:[xX]([0-9a-fA-F]+)|(\\d+));");

    private final HttpClient http;
    private final Duration timeout;
    private final String userAgent;

    public BandcampClient(HttpClient http, Duration timeout, String userAgent) {
        this.http = http;
        this.timeout = timeout;
        this.userAgent = userAgent;
    }

    public List<RiffItem> search(String query, int limit) {
        ObjectNode body = Json.MAPPER.createObjectNode();
        body.put("search_text", query);
        body.put("search_filter", "t");
        body.put("full_page", true);
        body.putNull("fan_id");
        HttpRequest request = HttpRequest.newBuilder(URI.create(SEARCH_URL))
                .timeout(timeout)
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Bandcamp search returned HTTP " + response.statusCode() + ".");
            }
            return parseSearch(Json.MAPPER.readTree(response.body()), limit);
        } catch (IOException e) {
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Bandcamp search could not be reached.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Bandcamp search was interrupted.");
        }
    }

    static List<RiffItem> parseSearch(JsonNode root, int limit) {
        List<RiffItem> items = new ArrayList<>();
        if (root == null) {
            return items;
        }
        JsonNode results = root.path("auto").path("results");
        if (!results.isArray()) {
            return items;
        }
        Map<String, Boolean> seen = new LinkedHashMap<>();
        for (JsonNode result : results) {
            if (items.size() >= limit) {
                break;
            }
            if (!"t".equals(VideoMetadata.text(result, "type"))) {
                continue;
            }
            String url = VideoMetadata.text(result, "item_url_path");
            URI uri = allowedTrackUrl(url);
            if (uri == null) {
                continue;
            }
            String id = encodeId(uri.toString());
            if (seen.putIfAbsent(id, Boolean.TRUE) != null) {
                continue;
            }
            items.add(new RiffItem(
                    RiffItem.BANDCAMP,
                    id,
                    "track",
                    VideoMetadata.text(result, "name"),
                    VideoMetadata.text(result, "band_name"),
                    VideoMetadata.text(result, "album_name"),
                    VideoMetadata.text(result, "img"),
                    null,
                    uri.toString(),
                    RiffItem.streamPath(RiffItem.BANDCAMP, id),
                    false
            ));
        }
        return items;
    }

    public RiffItem track(String id) {
        Page page = fetchPage(id);
        return new RiffItem(
                RiffItem.BANDCAMP, id, "track", page.title(), page.artist(), null, null,
                page.durationSeconds(), page.pageUrl(), RiffItem.streamPath(RiffItem.BANDCAMP, id), false
        );
    }

    public RiffStream stream(String id) {
        Page page = fetchPage(id);
        if (page.streamUrl() == null) {
            throw new ApiException(404, "RIFF_NO_STREAM", "Bandcamp has no streamable MP3 for this track.");
        }
        return RiffStream.redirect(page.streamUrl());
    }

    private Page fetchPage(String id) {
        URI uri = decodeId(id);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml")
                .GET()
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 404) {
                throw new ApiException(404, "RIFF_TRACK_NOT_FOUND", "Bandcamp track not found.");
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Bandcamp page returned HTTP " + response.statusCode() + ".");
            }
            return parsePage(response.body(), uri.toString());
        } catch (IOException e) {
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Bandcamp page could not be reached.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Bandcamp page request was interrupted.");
        }
    }

    static Page parsePage(String html, String pageUrl) {
        Matcher matcher = TRALBUM.matcher(html == null ? "" : html);
        if (!matcher.find()) {
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Bandcamp page format changed: no track data found.");
        }
        try {
            JsonNode data = Json.MAPPER.readTree(unescapeHtml(matcher.group(1)));
            JsonNode tracks = data.path("trackinfo");
            if (!tracks.isArray() || tracks.isEmpty()) {
                throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Bandcamp page format changed: no tracks found.");
            }
            JsonNode track = tracks.get(0);
            String title = VideoMetadata.text(track, "title");
            String artist = VideoMetadata.text(track, "artist");
            if (artist == null) {
                artist = VideoMetadata.text(data, "artist");
            }
            Integer duration = null;
            JsonNode durationNode = track.get("duration");
            if (durationNode != null && durationNode.isNumber()) {
                duration = (int) Math.round(durationNode.asDouble());
            }
            String stream = VideoMetadata.text(track.path("file"), "mp3-128", "mp3-v0", "ogg-vorbis", "aac-hi");
            if (stream != null && !allowedStreamUrl(stream)) {
                stream = null;
            }
            return new Page(title, artist, duration, stream, pageUrl);
        } catch (IOException e) {
            throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Bandcamp page track data was not valid JSON.");
        }
    }

    private static URI allowedTrackUrl(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            URI uri = URI.create(raw);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            String path = uri.getPath() == null ? "" : uri.getPath();
            boolean okHost = "https".equalsIgnoreCase(uri.getScheme())
                    && host.endsWith(".bandcamp.com")
                    && (path.startsWith("/track/") || path.startsWith("/album/"));
            return okHost ? uri : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean allowedStreamUrl(String raw) {
        try {
            URI uri = URI.create(raw);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && (host.endsWith(".bcbits.com") || host.endsWith(".bandcamp.com"));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String encodeId(String url) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(url.getBytes(StandardCharsets.UTF_8));
    }

    private static URI decodeId(String id) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(id), StandardCharsets.UTF_8);
            URI uri = allowedTrackUrl(raw);
            if (uri == null) {
                throw new ApiException(404, "RIFF_TRACK_NOT_FOUND", "Bandcamp track not found.");
            }
            return uri;
        } catch (IllegalArgumentException e) {
            throw new ApiException(404, "RIFF_TRACK_NOT_FOUND", "Bandcamp track not found.");
        }
    }

    static String unescapeHtml(String value) {
        Matcher numeric = NUMERIC_ENTITY.matcher(value);
        StringBuilder out = new StringBuilder(value.length());
        while (numeric.find()) {
            String replacement;
            try {
                int code = numeric.group(1) != null
                        ? Integer.parseInt(numeric.group(1), 16)
                        : Integer.parseInt(numeric.group(2));
                replacement = new String(Character.toChars(code));
            } catch (IllegalArgumentException e) {
                replacement = numeric.group();
            }
            numeric.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        numeric.appendTail(out);
        return out.toString()
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&");
    }

    record Page(String title, String artist, Integer durationSeconds, String streamUrl, String pageUrl) {
    }
}
