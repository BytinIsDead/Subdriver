package com.subdriver.riff;

/** One normalized music track returned by the Riff API. */
public record RiffItem(
        String source,
        String id,
        String type,
        String title,
        String artist,
        String album,
        String artworkUrl,
        Integer durationSeconds,
        String sourceUrl,
        String streamUrl,
        boolean restricted
) {
    public static final String YOUTUBE_MUSIC = "youtube_music";
    public static final String SOUNDCLOUD = "soundcloud";
    public static final String BANDCAMP = "bandcamp";

    public static String streamPath(String source, String id) {
        return "/riff/v1/stream/" + source + "/" + id;
    }
}
