package com.subdriver.riff;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.subdriver.util.Json;
import com.subdriver.web.ApiException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RiffProviderTest {

    @Test
    void bandcampSearchAndPageParsing() throws Exception {
        JsonNode search = Json.MAPPER.readTree("""
                {"auto":{"results":[
                  {"type":"t","name":"Track One","band_name":"Band Artist","album_name":"Album","img":"https://f4.bcbits.com/img/a.jpg","item_url_path":"https://art.bandcamp.com/track/one"},
                  {"type":"a","name":"Album","band_name":"Band Artist","item_url_path":"https://art.bandcamp.com/album/a"},
                  {"type":"t","name":"Bad Host","band_name":"X","item_url_path":"https://evil.example/track/x"}
                ]}}
                """);
        List<RiffItem> items = BandcampClient.parseSearch(search, 10);
        assertEquals(1, items.size());
        RiffItem item = items.get(0);
        assertEquals("bandcamp", item.source());
        assertEquals("Track One", item.title());
        assertEquals("Band Artist", item.artist());
        assertEquals("Album", item.album());
        assertEquals("https://art.bandcamp.com/track/one", item.sourceUrl());
        assertTrue(item.streamUrl().startsWith("/riff/v1/stream/bandcamp/"));

        String tralbum = "{\"artist\":\"Band Artist\",\"trackinfo\":[{\"title\":\"Track One\",\"artist\":null,\"duration\":123.4,\"file\":{\"mp3-128\":\"https://t4.bcbits.com/stream/x.mp3\"}}]}";
        String html = "<html><script data-tralbum=\"" + tralbum.replace("&", "&amp;").replace("\"", "&quot;") + "\"></script></html>";
        BandcampClient.Page page = BandcampClient.parsePage(html, "https://art.bandcamp.com/track/one");
        assertEquals("Track One", page.title());
        assertEquals("Band Artist", page.artist());
        assertEquals(123, page.durationSeconds());
        assertEquals("https://t4.bcbits.com/stream/x.mp3", page.streamUrl());

        ApiException bad = assertThrows(ApiException.class, () -> BandcampClient.parsePage("<html>changed</html>", "https://art.bandcamp.com/track/one"));
        assertEquals(502, bad.status());
        assertEquals("RIFF_SOURCE_UNAVAILABLE", bad.code());
    }

    @Test
    void soundCloudUsesClientCredentialsAndMapsTracks() throws Exception {
        AtomicInteger tokenCalls = new AtomicInteger();
        AtomicInteger trackCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> handleSoundCloud(exchange, tokenCalls, trackCalls));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            SoundCloudClient client = new SoundCloudClient(http, Duration.ofSeconds(3), "Subdriver-test", "cid", "secret", base, base);

            List<RiffItem> items = client.search("hello world", 5);
            assertEquals(1, items.size());
            RiffItem item = items.get(0);
            assertEquals("soundcloud", item.source());
            assertEquals("123", item.id());
            assertEquals("Song title", item.title());
            assertEquals("Metadata Artist", item.artist());
            assertEquals("https://soundcloud.com/uploader/song", item.sourceUrl());
            assertEquals(185, item.durationSeconds());

            RiffItem track = client.track("123");
            assertEquals("Song title", track.title());
            assertEquals(1, tokenCalls.get());
            assertEquals(1, trackCalls.get());

            SoundCloudClient unconfigured = new SoundCloudClient(http, Duration.ofSeconds(3), "Subdriver-test", "", "");
            assertFalse(unconfigured.available());
            ApiException missing = assertThrows(ApiException.class, () -> unconfigured.search("x", 5));
            assertEquals(503, missing.status());
            assertEquals("RIFF_SOURCE_NOT_CONFIGURED", missing.code());
        } finally {
            server.stop(0);
        }
    }

    private static void handleSoundCloud(HttpExchange exchange, AtomicInteger tokenCalls, AtomicInteger trackCalls) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if ("POST".equals(exchange.getRequestMethod()) && "/oauth/token".equals(path)) {
            tokenCalls.incrementAndGet();
            boolean goodBasic = auth != null && auth.startsWith("Basic ");
            if (!goodBasic) {
                respond(exchange, 401, "{}");
                return;
            }
            respond(exchange, 200, "{\"access_token\":\"tok-1\",\"expires_in\":3600}");
            return;
        }
        if (!"OAuth tok-1".equals(auth)) {
            respond(exchange, 401, "{\"code\":401}");
            return;
        }
        if ("/tracks".equals(path)) {
            if (!exchange.getRequestURI().getRawQuery().contains("access=playable")) {
                respond(exchange, 400, "{}");
                return;
            }
            respond(exchange, 200, """
                    {"collection":[{"id":123,"title":"Song title","duration":185000,"permalink_url":"https://soundcloud.com/uploader/song","artwork_url":"https://i1.sndcdn.com/a.jpg","access":"playable","metadata_artist":"Metadata Artist","user":{"username":"Uploader"}}]}
                    """);
            return;
        }
        if ("/tracks/123".equals(path)) {
            trackCalls.incrementAndGet();
            respond(exchange, 200, """
                    {"id":123,"title":"Song title","duration":185000,"permalink_url":"https://soundcloud.com/uploader/song","artwork_url":"https://i1.sndcdn.com/a.jpg","access":"playable","metadata_artist":"Metadata Artist","user":{"username":"Uploader"}}
                    """);
            return;
        }
        respond(exchange, 404, "{\"code\":404}");
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
