package com.subdriver.youtube;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YouTubeClientTest {
    private static final String BOT_CHECK = """
            {"playabilityStatus":{"status":"ERROR","reason":"Sign in to confirm you’re not a bot"}}
            """;
    private static final String OK_PLAYER = """
            {
              "playabilityStatus": {"status": "OK"},
              "videoDetails": {
                "videoId": "abc123",
                "title": "Test video",
                "lengthSeconds": "213",
                "keywords": ["music", "test"],
                "channelId": "UCgood",
                "shortDescription": "A description",
                "viewCount": "12345",
                "author": "Good Channel",
                "isLiveContent": false,
                "thumbnail": {"thumbnails": [
                  {"url": "https://i.ytimg.com/vi/abc123/default.jpg"},
                  {"url": "https://i.ytimg.com/vi/abc123/hqdefault.jpg"}
                ]}
              },
              "streamingData": {
                "adaptiveFormats": [
                  {"itag": 140, "url": "https://audio.example/low.m4a", "mimeType": "audio/mp4; codecs=\\"mp4a.40.2\\"",
                   "bitrate": 128000, "contentLength": "1000", "audioQuality": "AUDIO_QUALITY_MEDIUM",
                   "initRange": {"start": "0", "end": "700"}, "indexRange": {"start": "701", "end": "900"}},
                  {"itag": 251, "url": "https://audio.example/high.webm", "mimeType": "audio/webm; codecs=\\"opus\\"",
                   "bitrate": 160000, "contentLength": "1200", "audioQuality": "AUDIO_QUALITY_HIGH"},
                  {"itag": 137, "url": "https://video.example/1080.mp4", "mimeType": "video/mp4; codecs=\\"avc1.640028\\"",
                   "bitrate": 2500000, "width": 1920, "height": 1080, "fps": 30, "qualityLabel": "1080p",
                   "initRange": {"start": "0", "end": "700"}, "indexRange": {"start": "701", "end": "900"}},
                  {"itag": 248, "url": "https://video.example/1080.webm", "mimeType": "video/webm; codecs=\\"vp9\\"",
                   "bitrate": 2000000, "width": 1920, "height": 1080, "fps": 30, "qualityLabel": "1080p"}
                ],
                "formats": [
                  {"itag": 18, "url": "https://video.example/muxed.mp4",
                   "mimeType": "video/mp4; codecs=\\"avc1.42001E, mp4a.40.2\\"", "bitrate": 500000,
                   "width": 640, "height": 360, "fps": 30, "qualityLabel": "360p"}
                ]
              }
            }
            """;
    private static final String OK_NEXT = """
            {
              "contents": {
                "twoColumnWatchNextResults": {
                  "secondaryResults": {
                    "secondaryResults": {
                      "results": [
                        {"compactVideoRenderer": {
                          "videoId": "rel1",
                          "thumbnail": {"thumbnails": [{"url": "https://i.ytimg.com/vi/rel1/mqdefault.jpg"}]},
                          "title": {"runs": [{"text": "Related video"}]},
                          "longBylineText": {"runs": [{"text": "Other Channel",
                              "navigationEndpoint": {"browseEndpoint": {"browseId": "UCOther"}}}]},
                          "viewCountText": {"simpleText": "1,234 views"},
                          "lengthText": {"simpleText": "4:05"},
                          "publishedTimeText": {"simpleText": "2 years ago"},
                          "ownerBadges": [{"metadataBadgeRenderer": {"icon": {"iconType": "CHECK_CIRCLE_THICK"}}}]
                        }}
                      ]
                    }
                  }
                }
              }
            }
            """;
    private static final String AGE_GATED = """
            {"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in to confirm your age. This video may be inappropriate for some users."}}
            """;

    @Test
    void mapsPlayerAndNextRepliesToPipedShape(@TempDir Path tempDir) throws Exception {
        List<String> playerBodies = new ArrayList<>();
        try (FakeYouTube fake = new FakeYouTube(BOT_CHECK, OK_PLAYER, OK_NEXT, playerBodies)) {
            ObjectNode video = fake.client().fetchVideo("abc123");

            assertEquals(2, playerBodies.size(), "The first client is bot-checked, so the second client is tried.");
            assertEquals("Test video", video.get("title").asText());
            assertEquals("A description", video.get("description").asText());
            assertEquals("Good Channel", video.get("uploader").asText());
            assertEquals("/channel/UCgood", video.get("uploaderUrl").asText());
            assertEquals("https://i.ytimg.com/vi/abc123/hqdefault.jpg", video.get("thumbnailUrl").asText());
            assertEquals(213, video.get("duration").asInt());
            assertEquals(12345, video.get("views").asInt());
            assertFalse(video.get("restricted").asBoolean());
            assertEquals(2, video.get("audioStreams").size());
            assertEquals("https://audio.example/high.webm", video.get("audioStreams").get(1).get("url").asText());
            assertEquals(160000, video.get("audioStreams").get(1).get("bitrate").asInt());
            assertEquals("WEBM", video.get("audioStreams").get(1).get("format").asText());

            JsonNode videoStreams = video.get("videoStreams");
            assertEquals(3, videoStreams.size());
            JsonNode first = videoStreams.get(0);
            assertEquals("https://video.example/1080.mp4", first.get("url").asText());
            assertEquals(1080, first.get("height").asInt());
            assertEquals("1080p", first.get("quality").asText());
            assertEquals("avc1.640028", first.get("codec").asText());
            assertEquals(700, first.get("initEnd").asInt());
            assertTrue(first.get("videoOnly").asBoolean());
            JsonNode muxed = videoStreams.get(2);
            assertEquals("https://video.example/muxed.mp4", muxed.get("url").asText());
            assertFalse(muxed.get("videoOnly").asBoolean());

            JsonNode related = video.get("relatedStreams");
            assertEquals(1, related.size());
            JsonNode item = related.get(0);
            assertEquals("/watch?v=rel1", item.get("url").asText());
            assertEquals("stream", item.get("type").asText());
            assertEquals("Related video", item.get("title").asText());
            assertEquals("Other Channel", item.get("uploaderName").asText());
            assertEquals("/channel/UCOther", item.get("uploaderUrl").asText());
            assertEquals(245, item.get("duration").asInt());
            assertEquals(1234, item.get("views").asInt());
            assertTrue(item.get("uploaderVerified").asBoolean());
        }
    }

    @Test
    void reusesRecentVideoReply(@TempDir Path tempDir) throws Exception {
        List<String> playerBodies = new ArrayList<>();
        try (FakeYouTube fake = new FakeYouTube(OK_PLAYER, OK_PLAYER, OK_NEXT, playerBodies)) {
            YouTubeClient client = fake.client();
            ObjectNode first = client.fetchVideo("abc123");
            assertEquals(1, playerBodies.size());
            first.put("title", "Changed by caller");

            ObjectNode second = client.fetchVideo("abc123");

            assertEquals(1, playerBodies.size(), "A second fetch within the cache window must not call YouTube again.");
            assertEquals("Test video", second.get("title").asText(), "Callers must get their own copy of the cached reply.");
        }
    }

    @Test
    void ageGatedVideoComesBackRestrictedWithoutStreams(@TempDir Path tempDir) throws Exception {
        try (FakeYouTube fake = new FakeYouTube(AGE_GATED, AGE_GATED, OK_NEXT, new ArrayList<>())) {
            ObjectNode video = fake.client().fetchVideo("abc123");

            assertTrue(video.get("restricted").asBoolean());
            assertEquals(0, video.get("audioStreams").size());
            assertEquals(0, video.get("videoStreams").size());
        }
    }

    @Test
    void missingVideoThrowsNotFound(@TempDir Path tempDir) throws Exception {
        String gone = "{\"playabilityStatus\":{\"status\":\"ERROR\",\"reason\":\"Video unavailable\"}}";
        try (FakeYouTube fake = new FakeYouTube(gone, gone, OK_NEXT, new ArrayList<>())) {
            YouTubeClient.YouTubeException error = assertThrows(YouTubeClient.YouTubeException.class,
                    () -> fake.client().fetchVideo("abc123"));
            assertEquals(404, error.status());
        }
    }

    @Test
    void invalidVideoIdIsNotFound() {
        YouTubeClient client = new YouTubeClient(HttpClient.newHttpClient(), Duration.ofSeconds(2));
        YouTubeClient.YouTubeException error = assertThrows(YouTubeClient.YouTubeException.class,
                () -> client.fetchVideo("not a valid id"));
        assertEquals(404, error.status());
    }

    private static final class FakeYouTube implements AutoCloseable {
        private final HttpServer server;
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

        FakeYouTube(String firstPlayer, String secondPlayer, String next, List<String> playerBodies) throws IOException {
            AtomicInteger playerCalls = new AtomicInteger();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/player", exchange -> {
                String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                playerBodies.add(request);
                String reply = playerCalls.getAndIncrement() == 0 ? firstPlayer : secondPlayer;
                respond(exchange, reply);
            });
            server.createContext("/next", exchange -> respond(exchange, next));
            server.start();
        }

        YouTubeClient client() {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            return new YouTubeClient(http, Duration.ofSeconds(3), base + "/player", base + "/next");
        }

        private static void respond(HttpExchange exchange, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
