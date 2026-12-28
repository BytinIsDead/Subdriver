package com.subdriver.riff;

import com.fasterxml.jackson.databind.JsonNode;
import com.subdriver.model.UpstreamInstance;
import com.subdriver.repository.UpstreamInstanceRepository;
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
import java.util.List;

/**
 * YouTube Music access through the existing Piped instances. Piped exposes YouTube Music
 * searches with the music_songs filter. If an instance cannot answer that filter (some
 * public instances return 500), Riff retries as a normal video search.
 */
public final class PipedMusicClient {
    private final HttpClient http;
    private final UpstreamInstanceRepository instances;
    private final Duration timeout;
    private final String userAgent;

    public PipedMusicClient(HttpClient http, UpstreamInstanceRepository instances, Duration timeout, String userAgent) {
        this.http = http;
        this.instances = instances;
        this.timeout = timeout;
        this.userAgent = userAgent;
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
        if (id == null || !id.matches("^[A-Za-z0-9_-]{1,64}$")) {
            throw new ApiException(404, "RIFF_TRACK_NOT_FOUND", "YouTube Music track not found.");
        }
        JsonNode data = getJson("/streams/" + id, upstreamToken);
        String title = VideoMetadata.text(data, "title");
        String artist = VideoMetadata.text(data, "uploader", "uploaderName");
        Long duration = VideoMetadata.durationSeconds(data);
        if (bestAudioUrl(data) == null) {
            throw new ApiException(404, "RIFF_NO_STREAM", "Piped returned no playable audio stream for this video.");
        }
        return new RiffItem(
                RiffItem.YOUTUBE_MUSIC, id, "track", title, artist, null,
                VideoMetadata.text(data, "thumbnailUrl", "thumbnail"),
                duration == null ? null : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, duration)),
                "https://music.youtube.com/watch?v=" + id,
                RiffItem.streamPath(RiffItem.YOUTUBE_MUSIC, id)
        );
    }

    public RiffStream stream(String id, String upstreamToken) {
        if (id == null || !id.matches("^[A-Za-z0-9_-]{1,64}$")) {
            throw new ApiException(404, "RIFF_TRACK_NOT_FOUND", "YouTube Music track not found.");
        }
        JsonNode data = getJson("/streams/" + id, upstreamToken);
        String audio = bestAudioUrl(data);
        if (audio == null) {
            throw new ApiException(404, "RIFF_NO_STREAM", "Piped returned no playable audio stream for this video.");
        }
        return RiffStream.redirect(audio);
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
                    RiffItem.streamPath(RiffItem.YOUTUBE_MUSIC, id)
            ));
        }
        return items;
    }

    static String bestAudioUrl(JsonNode data) {
        JsonNode streams = data == null ? null : data.get("audioStreams");
        if (streams == null || !streams.isArray()) {
            return null;
        }
        String best = null;
        long bestBitrate = -1;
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
