package com.subdriver.riff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.subdriver.model.UpstreamInstance;
import com.subdriver.repository.UpstreamInstanceRepository;
import com.subdriver.service.VideoMetadata;
import com.subdriver.util.Json;
import com.subdriver.web.ApiException;
import com.subdriver.youtube.YouTubeClient;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * YouTube Music access. Piped answers searches with the music_songs filter (falling back to a
 * normal video search when an instance cannot answer that filter). Single-track data and audio
 * come from the custom YouTube client; Piped is the backup for track and stream lookups.
 */
public final class PipedMusicClient {
    private static final Pattern ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final HttpClient http;
    private final UpstreamInstanceRepository instances;
    private final Duration timeout;
    private final String userAgent;
    private final YouTubeClient youtube;

    public PipedMusicClient(HttpClient http, UpstreamInstanceRepository instances, Duration timeout,
                            String userAgent, YouTubeClient youtube) {
        this.http = http;
        this.instances = instances;
        this.timeout = timeout;
        this.userAgent = userAgent;
        this.youtube = youtube;
    }

    public boolean available() {
        return !instances.findEnabled().isEmpty();
    }

    public List<RiffItem> search(String query, int limit, String upstreamToken) {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8).replace("+", "%20");
        try {
            return parseSearch(getJson("/search?q=" + encoded + "&filter=music_songs", upstreamToken), limit);
        } catch (ApiException e) {
            if (e.status() != 502) {
                throw e;
            }
            return parseSearch(getJson("/search?q=" + encoded + "&filter=videos", upstreamToken), limit);
        }
    }

    public RiffItem track(String id, String upstreamToken) {
        validateId(id);
        JsonNode data = videoData(id, upstreamToken);
        return toTrackItem(id, data);
    }

    public RiffStream stream(String id, String upstreamToken) {
        validateId(id);
        JsonNode data = videoData(id, upstreamToken);
        String audio = bestAudioUrl(data);
        if (audio == null) {
            throw new ApiException(404, "RIFF_NO_STREAM", "No playable audio stream for this YouTube video.");
        }
        return RiffStream.proxy(audio, null);
    }

    /** Custom YouTube client first; Piped only when that client fails and an instance is enabled. */
    private JsonNode videoData(String id, String upstreamToken) {
        try {
            return youtube.fetchVideo(id);
        } catch (YouTubeClient.YouTubeException e) {
            if (e.status() == 404) {
                throw new ApiException(404, "RIFF_TRACK_NOT_FOUND", "YouTube Music track not found.");
            }
            if (!available()) {
                throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", e.getMessage());
            }
            try {
                return getJson("/streams/" + id, upstreamToken);
            } catch (ApiException pipedError) {
                throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE",
                        "YouTube parser failed (" + e.getMessage() + ") and Piped failed (" + pipedError.getMessage() + ").");
            }
        }
    }

    private static RiffItem toTrackItem(String id, JsonNode data) {
        String title = VideoMetadata.text(data, "title");
        String artist = VideoMetadata.text(data, "uploader", "uploaderName");
        Long duration = VideoMetadata.durationSeconds(data);
        boolean restricted = VideoMetadata.isRestricted(data);
        if (!restricted && bestAudioUrl(data) == null) {
            throw new ApiException(404, "RIFF_NO_STREAM", "No playable audio stream for this YouTube video.");
        }
        return new RiffItem(
                RiffItem.YOUTUBE_MUSIC, id, "track", title, artist, null,
                VideoMetadata.text(data, "thumbnailUrl", "thumbnail"),
                duration == null ? null : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, duration)),
                "https://music.youtube.com/watch?v=" + id,
                RiffItem.streamPath(RiffItem.YOUTUBE_MUSIC, id),
                restricted
        );
    }

    private static void validateId(String id) {
        if (id == null || !ID_PATTERN.matcher(id).matches()) {
            throw new ApiException(404, "RIFF_TRACK_NOT_FOUND", "YouTube Music track not found.");
        }
    }

    static List<RiffItem> parseSearch(JsonNode root, int limit) {
        List<RiffItem> items = new ArrayList<>();
        JsonNode array = root == null ? null : root.get("items");
        if (array == null || !array.isArray()) {
            return items;
        }
        for (JsonNode node : array) {
            if (items.size() >= limit) {
                break;
            }
            String id = VideoMetadata.videoId(node);
            if (id == null || !"stream".equals(VideoMetadata.text(node, "type"))) {
                continue;
            }
            Long duration = VideoMetadata.durationSeconds(node);
            items.add(new RiffItem(
                    RiffItem.YOUTUBE_MUSIC, id, "track",
                    VideoMetadata.text(node, "title"),
                    VideoMetadata.text(node, "uploaderName", "uploader"),
                    null,
                    VideoMetadata.text(node, "thumbnail", "thumbnailUrl"),
                    duration == null ? null : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, duration)),
                    "https://music.youtube.com/watch?v=" + id,
                    RiffItem.streamPath(RiffItem.YOUTUBE_MUSIC, id),
                    false
            ));
        }
        return items;
    }

    static String bestAudioUrl(JsonNode data) {
        JsonNode streams = data == null ? null : data.get("audioStreams");
        String best = null;
        long bestBitrate = -1;
        if (streams != null && streams.isArray()) {
            for (JsonNode stream : streams) {
                String url = VideoMetadata.text(stream, "url");
                if (url == null || !url.startsWith("https://") && !url.startsWith("http://")) {
                    continue;
                }
                long bitrate = stream.path("bitrate").asLong(0);
                if (bitrate > bestBitrate) {
                    bestBitrate = bitrate;
                    best = url;
                }
            }
        }
        return best;
    }

    private JsonNode getJson(String pathAndQuery, String upstreamToken) {
        List<UpstreamInstance> enabled = instances.findEnabled();
        if (enabled.isEmpty()) {
            throw new ApiException(503, "NO_UPSTREAM", "No enabled Piped instance for YouTube Music.");
        }
        ApiException last = new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Every Piped instance failed.");
        for (UpstreamInstance instance : enabled) {
            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(instance.baseUrl() + pathAndQuery))
                        .timeout(timeout)
                        .header("User-Agent", userAgent)
                        .header("Accept", "application/json")
                        .GET();
                if (upstreamToken != null && !upstreamToken.isBlank()) {
                    builder.header("Authorization", "Bearer " + upstreamToken);
                }
                HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                if (status == 404) {
                    throw new ApiException(404, "RIFF_TRACK_NOT_FOUND", "Piped could not find this video.");
                }
                if (status < 200 || status >= 300) {
                    last = new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Piped returned HTTP " + status + ".");
                    if (status >= 500 || status == 429) {
                        continue;
                    }
                    break;
                }
                JsonNode node = Json.MAPPER.readTree(response.body());
                if (node == null || !node.isObject()) {
                    last = new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Piped returned an unexpected JSON shape.");
                    continue;
                }
                if (node.has("error") || node.has("message") && !node.has("title")) {
                    last = new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Piped returned an error for this video.");
                    continue;
                }
                return node;
            } catch (IOException e) {
                last = new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Piped request failed.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ApiException(502, "RIFF_SOURCE_UNAVAILABLE", "Piped request was interrupted.");
            }
        }
        throw last;
    }
}
