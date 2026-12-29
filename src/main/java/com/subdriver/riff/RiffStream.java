package com.subdriver.riff;

/**
 * How Riff should send the client to audio. Bandcamp stream URLs can be redirected to
 * directly. YouTube URLs are tied to the server's IP and SoundCloud URLs need the app token,
 * so Subdriver fetches them and streams the audio to the client.
 */
public record RiffStream(String location, boolean proxy, String authorization) {
    public static RiffStream redirect(String url) {
        return new RiffStream(url, false, null);
    }

    public static RiffStream proxy(String url, String authorization) {
        return new RiffStream(url, true, authorization);
    }
}
