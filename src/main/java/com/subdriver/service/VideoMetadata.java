package com.subdriver.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tolerant readers for Piped's JSON shapes. Piped instances differ slightly in which fields
 * they send, so every check accepts more than one common field name.
 */
public final class VideoMetadata {
    private static final Set<String> MATURE_CATEGORY_MARKERS = Set.of(
            "adult", "mature", "nsfw", "explicit", "18+", "restricted", "porn", "xxx"
    );
    private static final Pattern CHANNEL_PATH = Pattern.compile("/(?:channel|c|user)/([^/?#]+)");
    private static final Pattern HANDLE_PATH = Pattern.compile("/@([^/?#]+)");
    private static final Pattern VIDEO_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private VideoMetadata() {
    }

    public static String text(JsonNode node, String... fields) {
        if (node == null) {
            return null;
        }
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value != null && value.isTextual()) {
                String text = value.asText().trim();
                if (!text.isEmpty()) {
                    return text;
                }
            }
        }
        return null;
    }

    public static boolean bool(JsonNode node, String... fields) {
        if (node == null) {
            return false;
        }
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value == null) {
                continue;
            }
            if (value.isBoolean()) {
                return value.asBoolean();
            }
            if (value.isNumber()) {
                return value.asInt() != 0;
            }
            if (value.isTextual()) {
                String text = value.asText().trim().toLowerCase(Locale.ROOT);
                if ("true".equals(text) || "1".equals(text)) {
                    return true;
                }
                if ("false".equals(text) || "0".equals(text)) {
                    return false;
                }
            }
        }
        return false;
    }

    public static Long durationSeconds(JsonNode node) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get("duration");
        if (value == null) {
            return null;
        }
        if (value.isNumber()) {
            return value.asLong();
        }
        if (value.isTextual()) {
            try {
                return Long.parseLong(value.asText().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public static boolean isRestricted(JsonNode node) {
        return bool(node, "restricted", "ageRestricted", "isRestricted");
    }

    /** Shorts as flagged by the upstream (flag, type, or /shorts/ URL). */
    public static boolean isShort(JsonNode node) {
        if (bool(node, "isShort", "short")) {
            return true;
        }
        String type = lower(text(node, "type"));
        if ("short".equals(type) || "shorts".equals(type)) {
            return true;
        }
        String url = lower(text(node, "url"));
        return url != null && url.contains("/shorts/");
    }

    /** Shorts flagged by the upstream, or any video with a 1-60 second duration. */
    public static boolean isShortByDuration(JsonNode node) {
        if (isShort(node)) {
            return true;
        }
        Long duration = durationSeconds(node);
        return duration != null && duration >= 1 && duration <= 60;
    }

    public static boolean isLivestream(JsonNode node) {
        if (bool(node, "isLive", "livestream", "live")) {
            return true;
        }
        String type = lower(text(node, "type"));
        if ("livestream".equals(type) || "live".equals(type)) {
            return true;
        }
        Long duration = durationSeconds(node);
        return duration != null && duration < 0;
    }

    public static String category(JsonNode node) {
        return text(node, "category");
    }

    /** True when a category label explicitly marks mature/adult content. */
    public static boolean isMatureCategory(JsonNode node) {
        String category = lower(category(node));
        if (category == null) {
            return false;
        }
        for (String marker : MATURE_CATEGORY_MARKERS) {
            if (category.equals(marker) || category.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    public static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    public static String normalizeKeyword(String value) {
        if (value == null) {
            return "";
        }
        return Normalizer.normalize(value, Normalizer.Form.NFKC)
                .trim()
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ");
    }

    /**
     * Normalizes channel references to one comparable token:
     * channel URLs become their channel ID, @handles drop the @, and plain names are lower-cased.
     */
    public static String normalizeChannel(String value) {
        if (value == null) {
            return "";
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC)
                .trim()
                .replaceAll("\\s+", " ")
                .toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return "";
        }

        int scheme = normalized.indexOf("://");
        if (scheme >= 0) {
            normalized = normalized.substring(scheme + 3);
            int slash = normalized.indexOf('/');
            normalized = slash >= 0 ? normalized.substring(slash) : "";
        } else {
            for (String host : List.of("www.youtube.com/", "m.youtube.com/", "music.youtube.com/", "youtube.com/")) {
                if (normalized.startsWith(host)) {
                    normalized = normalized.substring(host.length() - 1);
                    break;
                }
            }
        }

        int cut = firstIndexOf(normalized, '?', '#');
        if (cut >= 0) {
            normalized = normalized.substring(0, cut);
        }
        if (normalized.isEmpty()) {
            return "";
        }
        if (!normalized.startsWith("/")
                && (normalized.startsWith("channel/") || normalized.startsWith("c/")
                || normalized.startsWith("user/") || normalized.startsWith("@"))) {
            normalized = "/" + normalized;
        }

        Matcher channel = CHANNEL_PATH.matcher(normalized);
        if (channel.find()) {
            return channel.group(1);
        }
        Matcher handle = HANDLE_PATH.matcher(normalized);
        if (handle.find()) {
            return handle.group(1);
        }
        return normalized.replaceAll("^[/@]+", "").replaceAll("/+$", "");
    }

    /**
     * Channel identifiers that a channel blocklist rule can match for this item.
     */
    public static Set<String> channelCandidates(JsonNode node) {
        Set<String> candidates = new LinkedHashSet<>();
        if (node == null || !node.isObject()) {
            return candidates;
        }
        for (String field : List.of("uploaderUrl", "uploaderName", "uploader", "channelId", "channelUrl",
                "channelName", "author", "authorUrl", "name")) {
            addCandidate(candidates, text(node, field));
        }

        String type = lower(text(node, "type"));
        boolean channelLike = "channel".equals(type)
                || node.has("subscriberCount") || node.has("relatedStreams")
                || node.has("avatarUrl") || node.has("bannerUrl");
        String url = text(node, "url");
        if (url != null && (channelLike || !isVideoOrPlaylistUrl(url))) {
            addCandidate(candidates, url);
        }
        if (channelLike) {
            addCandidate(candidates, text(node, "name"));
            addCandidate(candidates, text(node, "id"));
        }
        return candidates;
    }

    private static void addCandidate(Set<String> candidates, String value) {
        String normalized = normalizeChannel(value);
        if (!normalized.isEmpty()) {
            candidates.add(normalized);
        }
    }

    private static boolean isVideoOrPlaylistUrl(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.contains("/watch") || lower.contains("/playlist") || lower.contains("list=")
                || lower.contains("/shorts/") || lower.contains("/live/")
                || lower.contains("/results") || lower.contains("/embed/");
    }

    /** Lower-cased text that keyword blocklist entries are matched against. */
    public static String keywordHaystack(JsonNode node) {
        if (node == null) {
            return "";
        }
        StringBuilder haystack = new StringBuilder();
        for (String field : List.of("title", "description", "shortDescription", "category",
                "uploader", "uploaderName", "channelName", "name")) {
            String value = text(node, field);
            if (value != null) {
                haystack.append(normalizeKeyword(value)).append(' ');
            }
        }
        JsonNode tags = node.get("tags");
        if (tags != null && tags.isArray()) {
            for (JsonNode tag : tags) {
                if (tag.isTextual()) {
                    haystack.append(normalizeKeyword(tag.asText())).append(' ');
                }
            }
        } else if (tags != null && tags.isTextual()) {
            haystack.append(normalizeKeyword(tags.asText())).append(' ');
        }
        return haystack.toString();
    }

    /** Extracts a video ID from an explicit field or from Piped's {@code url} field. */
    public static String videoId(JsonNode node) {
        String explicit = text(node, "videoId");
        if (explicit != null && VIDEO_ID.matcher(explicit).matches()) {
            return explicit;
        }
        String url = text(node, "url");
        if (url == null) {
            return null;
        }

        int queryAt = url.indexOf('?');
        if (queryAt >= 0) {
            String query = url.substring(queryAt + 1);
            int hash = query.indexOf('#');
            if (hash >= 0) {
                query = query.substring(0, hash);
            }
            for (String pair : query.split("&")) {
                int equals = pair.indexOf('=');
                if (equals > 0 && "v".equals(pair.substring(0, equals))) {
                    String value = decode(pair.substring(equals + 1));
                    if (VIDEO_ID.matcher(value).matches()) {
                        return value;
                    }
                }
            }
        }

        String path = url;
        if (queryAt >= 0) {
            path = path.substring(0, queryAt);
        }
        int hash = path.indexOf('#');
        if (hash >= 0) {
            path = path.substring(0, hash);
        }
        for (String prefix : List.of("/shorts/", "/live/", "/embed/")) {
            int at = path.indexOf(prefix);
            if (at >= 0) {
                String rest = path.substring(at + prefix.length());
                int slash = rest.indexOf('/');
                if (slash >= 0) {
                    rest = rest.substring(0, slash);
                }
                rest = decode(rest);
                if (VIDEO_ID.matcher(rest).matches()) {
                    return rest;
                }
            }
        }
        return null;
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private static int firstIndexOf(String value, char first, char second) {
        int a = value.indexOf(first);
        int b = value.indexOf(second);
        if (a < 0) {
            return b;
        }
        if (b < 0) {
            return a;
        }
        return Math.min(a, b);
    }
}
