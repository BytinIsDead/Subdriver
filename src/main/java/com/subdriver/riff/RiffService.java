package com.subdriver.riff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.subdriver.security.AuthPrincipal;
import com.subdriver.service.AgeRatingFilter;
import com.subdriver.service.ProfileService;
import com.subdriver.service.VideoMetadata;
import com.subdriver.util.Json;
import com.subdriver.web.ApiException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Riff v1: one music API over YouTube Music, SoundCloud, and Bandcamp. Results pass
 * through the same profile age-tier and blocklist checks as Piped content.
 */
public final class RiffService {
    public static final List<String> SOURCES = List.of(
            RiffItem.YOUTUBE_MUSIC, RiffItem.SOUNDCLOUD, RiffItem.BANDCAMP
    );

    private final PipedMusicClient piped;
    private final SoundCloudClient soundcloud;
    private final BandcampClient bandcamp;
    private final ProfileService profiles;
    private final AgeRatingFilter ageFilter;
    private final HttpClient http;
    private final Duration timeout;
    private final String userAgent;

    public RiffService(HttpClient http, Duration timeout, String userAgent,
                       PipedMusicClient piped, SoundCloudClient soundcloud, BandcampClient bandcamp,
                       ProfileService profiles, AgeRatingFilter ageFilter) {
        this.http = http;
        this.timeout = timeout;
        this.userAgent = userAgent;
        this.piped = piped;
        this.soundcloud = soundcloud;
        this.bandcamp = bandcamp;
        this.profiles = profiles;
        this.ageFilter = ageFilter;
    }

    public List<Map<String, Object>> sources() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(sourceInfo(RiffItem.YOUTUBE_MUSIC, piped.available(),
                "Search needs at least one enabled Piped instance."));
        list.add(sourceInfo(RiffItem.SOUNDCLOUD, soundcloud.available(),
                "Set RIFF_SOUNDCLOUD_CLIENT_ID and RIFF_SOUNDCLOUD_CLIENT_SECRET."));
        list.add(sourceInfo(RiffItem.BANDCAMP, true, "Uses Bandcamp public pages; no API key."));
        return list;
    }

    public Map<String, Object> search(long profileId, String rawQuery, String rawSource, int limit) {
        ProfileService.ProxyProfile profile = profiles.loadForProxy(profileId);
        String query = rawQuery == null ? "" : rawQuery.trim();
        if (query.isEmpty()) {
            throw new ApiException(400, "RIFF_INVALID_QUERY", "Query parameter q is required.");
        }
        if (query.length() > 200) {
            throw new ApiException(400, "RIFF_INVALID_QUERY", "Query parameter q must be at most 200 characters.");
        }
        List<String> selected = parseSources(rawSource);
        boolean single = selected.size() == 1 && rawSource != null && !rawSource.isBlank();

        List<RiffItem> kept = new ArrayList<>();
        Map<String, String> errors = new LinkedHashMap<>();
        int filtered = 0;
        for (String source : selected) {
            try {
                List<RiffItem> found = switch (source) {
                    case RiffItem.YOUTUBE_MUSIC -> piped.search(query, limit, profile.upstreamToken());
                    case RiffItem.SOUNDCLOUD -> soundcloud.search(query, limit);
                    case RiffItem.BANDCAMP -> bandcamp.search(query, limit);
                    default -> List.of();
                };
                for (RiffItem item : found) {
                    if (ageFilter.inspectVideo(toFilterNode(item), profile.policy()).allowed()) {
                        kept.add(item);
                    } else {
                        filtered++;
                    }
                }
            } catch (ApiException e) {
                if (single) {
                    throw e;
                }
                errors.put(source, e.code() + ": " + e.getMessage());
            }
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query);
        body.put("items", kept);
        body.put("filtered", filtered);
        if (!errors.isEmpty()) {
            body.put("errors", errors);
        }
        return body;
    }

    public RiffItem track(long profileId, String sourceParam, String id) {
        ProfileService.ProxyProfile profile = profiles.loadForProxy(profileId);
        String source = canonicalSource(sourceParam);
        RiffItem item = switch (source) {
            case RiffItem.YOUTUBE_MUSIC -> piped.track(id, profile.upstreamToken());
            case RiffItem.SOUNDCLOUD -> soundcloud.track(id);
            case RiffItem.BANDCAMP -> bandcamp.track(id);
            default -> throw new ApiException(400, "RIFF_INVALID_SOURCE", "Unknown Riff source.");
        };
        assertAllowed(source, id, item, profile);
        return item;
    }

    public RiffStream stream(long profileId, String sourceParam, String id) {
        ProfileService.ProxyProfile profile = profiles.loadForProxy(profileId);
        String source = canonicalSource(sourceParam);
        RiffItem item = switch (source) {
            case RiffItem.YOUTUBE_MUSIC -> piped.track(id, profile.upstreamToken());
            case RiffItem.SOUNDCLOUD -> soundcloud.track(id);
            case RiffItem.BANDCAMP -> bandcamp.track(id);
            default -> throw new ApiException(400, "RIFF_INVALID_SOURCE", "Unknown Riff source.");
        };
        assertAllowed(source, id, item, profile);
        return switch (source) {
            case RiffItem.YOUTUBE_MUSIC -> piped.stream(id, profile.upstreamToken());
            case RiffItem.SOUNDCLOUD -> soundcloud.stream(id);
            case RiffItem.BANDCAMP -> bandcamp.stream(id);
            default -> throw new ApiException(400, "RIFF_INVALID_SOURCE", "Unknown Riff source.");
        };
    }

    public HttpResponse<InputStream> openStream(RiffStream stream, String range) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(stream.location()))
                .timeout(timeout)
                .header("User-Agent", userAgent)
                .header("Accept", "*/*")
                .GET();
        if (stream.authorization() != null && !stream.authorization().isBlank()) {
            builder.header("Authorization", stream.authorization());
        }
        if (range != null && !range.isBlank()) {
            builder.header("Range", range);
        }
        try {
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new ApiException(502, "RIFF_STREAM_FAILED", "Audio stream could not be reached.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(502, "RIFF_STREAM_FAILED", "Audio stream request was interrupted.");
        }
    }

    private void assertAllowed(String source, String id, RiffItem item, ProfileService.ProxyProfile profile) {
        AgeRatingFilter.Decision decision = ageFilter.inspectVideo(toFilterNode(item), profile.policy());
        if (!decision.allowed()) {
            throw new RiffBlockedException(source, id, profile.profile().id(), profile.profile().name(),
                    profile.policy().ageTier(), decision);
        }
    }

    private static JsonNode toFilterNode(RiffItem item) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("type", "stream");
        node.put("title", item.title());
        node.put("uploaderName", item.artist());
        node.put("uploaderUrl", item.sourceUrl());
        node.put("url", item.sourceUrl());
        if (item.durationSeconds() != null) {
            node.put("duration", item.durationSeconds());
        }
        node.put("restricted", item.restricted());
        return node;
    }

    private List<String> parseSources(String rawSource) {
        if (rawSource == null || rawSource.isBlank()) {
            return SOURCES;
        }
        Set<String> selected = new LinkedHashSet<>();
        for (String part : rawSource.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            selected.add(canonicalSource(trimmed));
        }
        if (selected.isEmpty()) {
            throw new ApiException(400, "RIFF_INVALID_SOURCE", "Unknown Riff source. Use youtube_music, soundcloud, or bandcamp.");
        }
        return new ArrayList<>(selected);
    }

    private static String canonicalSource(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "youtube_music", "youtube-music", "youtube", "ytmusic" -> RiffItem.YOUTUBE_MUSIC;
            case "soundcloud" -> RiffItem.SOUNDCLOUD;
            case "bandcamp" -> RiffItem.BANDCAMP;
            default -> throw new ApiException(400, "RIFF_INVALID_SOURCE",
                    "Unknown Riff source '" + raw + "'. Use youtube_music, soundcloud, or bandcamp.");
        };
    }

    private static Map<String, Object> sourceInfo(String name, boolean available, String reason) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", name);
        info.put("available", available);
        if (!available) {
            info.put("reason", reason);
        }
        return info;
    }
}
