package com.subdriver;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.subdriver.config.AppConfig;
import com.subdriver.db.Database;
import com.subdriver.model.HealthStatus;
import com.subdriver.model.UpstreamInstance;
import com.subdriver.repository.UpstreamInstanceRepository;
import com.subdriver.service.UpstreamService;
import com.subdriver.util.Json;
import com.subdriver.youtube.YouTubeClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end test with two fake Piped instances, a real SQLite file, the real Javalin server,
 * and HTTP calls as Backflow and the admin dashboard would make them.
 */
class SubdriverIntegrationTest {
    private static final String ADMIN_PASSWORD = "admin-pass-123";
    private static final String MEMBER_PASSWORD = "member-pass-123";
    private static final String PLAIN_STREAM_JSON = "{ \"title\" : \"Plain video\" , \"uploader\" : \"Good Channel\" , \"uploaderUrl\" : \"/channel/UCgood\" , \"duration\" : 300 }";
    private static final String RSS_FEED = "<?xml version=\"1.0\"?><feed xmlns=\"http://www.w3.org/2005/Atom\"><title>Test feed</title></feed>";
    private static final String SPONSORS_JSON = "{\"hash\":\"abc\",\"segments\":[]}";
    private static final String RAW_SUGGESTIONS_JSON = "[ \"alpha\" , \"beta\" ]";

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private String base;

    @Test
    void fullHouseholdAndProxyFlow(@TempDir Path tempDir) throws Exception {
        try (FakePiped primary = new FakePiped(true); FakePiped backup = new FakePiped(false)) {
            AppConfig config = new AppConfig(
                    "127.0.0.1", 0, tempDir.resolve("subdriver.db").toString(),
                    List.of(primary.baseUrl(), backup.baseUrl()),
                    1, Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(2), 2 * 1024 * 1024,
                    "", "", false
            );
            try (SubdriverApp app = SubdriverApp.start(config, unavailableYouTube())) {
                base = "http://127.0.0.1:" + app.port();
                runFlow(primary, backup);
            }
        }
    }

    @Test
    void riffYoutubeMusicSearchTrackAndStream(@TempDir Path tempDir) throws Exception {
        try (FakePiped primary = new FakePiped(false)) {
            AppConfig config = new AppConfig(
                    "127.0.0.1", 0, tempDir.resolve("riff.db").toString(),
                    List.of(primary.baseUrl()),
                    1, Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(2), 2 * 1024 * 1024,
                    "", "", false
            );
            try (SubdriverApp app = SubdriverApp.start(config, unavailableYouTube())) {
                base = "http://127.0.0.1:" + app.port();
                assertEquals(201, call("POST", "/subdriver/api/auth/register",
                        node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}"), null).status());
                String admin = json(call("POST", "/subdriver/api/auth/login",
                        node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}"), null)).get("token").asText();
                Response created = call("POST", "/subdriver/api/profiles",
                        node("{\"name\":\"Music Kid\",\"ageTier\":\"EVERYONE\"}"), admin);
                assertEquals(201, created.status(), created.body());
                long profileId = json(created).get("id").asLong();
                Response login = call("POST", "/subdriver/api/auth/login",
                        node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\",\"profileId\":" + profileId + "}"), null);
                assertEquals(200, login.status(), login.body());
                String token = json(login).get("token").asText();

                Response noAuth = call("GET", "/riff/v1/search?q=song", null, null);
                assertEquals(401, noAuth.status(), noAuth.body());
                assertEquals("UNAUTHORIZED", json(noAuth).get("error").asText());
                Response accountToken = call("GET", "/riff/v1/search?q=song", null, admin);
                assertEquals(401, accountToken.status(), accountToken.body());
                assertEquals("PROFILE_TOKEN_REQUIRED", json(accountToken).get("error").asText());

                Response sources = call("GET", "/riff/v1/sources", null, token);
                assertEquals(200, sources.status(), sources.body());
                JsonNode sourceList = json(sources).get("sources");
                assertEquals("youtube_music", sourceList.get(0).get("name").asText());
                assertTrue(sourceList.get(0).get("available").asBoolean());
                assertEquals("soundcloud", sourceList.get(1).get("name").asText());
                assertFalse(sourceList.get(1).get("available").asBoolean());
                assertEquals("bandcamp", sourceList.get(2).get("name").asText());
                assertTrue(sourceList.get(2).get("available").asBoolean());

                Response search = call("GET", "/riff/v1/search?q=song&source=youtube_music", null, token);
                assertEquals(200, search.status(), search.body());
                JsonNode searchBody = json(search);
                assertEquals(1, searchBody.get("filtered").asInt());
                assertEquals(1, searchBody.get("items").size());
                JsonNode first = searchBody.get("items").get(0);
                assertEquals("youtube_music", first.get("source").asText());
                assertEquals("Allowed tune", first.get("title").asText());
                assertEquals("Good Artist", first.get("artist").asText());
                assertEquals(200, first.get("durationSeconds").asInt());
                assertEquals("/riff/v1/stream/youtube_music/song111", first.get("streamUrl").asText());

                Response mixed = call("GET", "/riff/v1/search?q=song&source=youtube_music,soundcloud", null, token);
                assertEquals(200, mixed.status(), mixed.body());
                assertTrue(json(mixed).get("errors").get("soundcloud").asText().contains("RIFF_SOURCE_NOT_CONFIGURED"));
                assertEquals(1, json(mixed).get("items").size());

                Response track = call("GET", "/riff/v1/tracks/youtube_music/song111", null, token);
                assertEquals(200, track.status(), track.body());
                assertEquals("Allowed tune", json(track).get("title").asText());
                assertEquals("https://music.youtube.com/watch?v=song111", json(track).get("sourceUrl").asText());

                Response blocked = call("GET", "/riff/v1/tracks/youtube_music/short111", null, token);
                assertEquals(403, blocked.status(), blocked.body());
                assertEquals("AGE_RESTRICTED", json(blocked).get("error").asText());
                assertEquals("SHORTS", json(blocked).get("rule").asText());
                assertEquals("youtube_music", json(blocked).get("source").asText());

                Response stream = call("GET", "/riff/v1/stream/youtube_music/song111", null, token);
                assertEquals(200, stream.status(), stream.body());
                assertTrue(stream.headers().firstValue("Location").isEmpty());
                assertTrue(stream.headers().firstValue("Content-Type").orElse("").contains("audio/mpeg"));
                assertEquals("fake-audio", stream.body());

                Response ranged = call("GET", "/riff/v1/stream/youtube_music/song111", null, token,
                        Map.of("Range", "bytes=0-3"));
                assertEquals(206, ranged.status(), ranged.body());
                assertEquals("fake", ranged.body());
                assertEquals("bytes 0-3/10", ranged.headers().firstValue("Content-Range").orElse(""));
            }
        }
    }

    @Test
    void customYoutubeServesVideoAndRiffWithoutPiped(@TempDir Path tempDir) throws Exception {
        HttpServer fakeYouTube = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeYouTube.createContext("/player", exchange -> {
            JsonNode request = node(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String videoId = request.path("videoId").asText();
            String reply = switch (videoId) {
                case "abc123" -> """
                        {
                          "playabilityStatus": {"status": "OK"},
                          "videoDetails": {
                            "videoId": "abc123", "title": "Custom video", "lengthSeconds": "200",
                            "channelId": "UCcustom", "shortDescription": "Custom description",
                            "viewCount": "500", "author": "Custom Channel", "isLiveContent": false,
                            "thumbnail": {"thumbnails": [{"url": "https://i.ytimg.com/vi/abc123/hqdefault.jpg"}]}
                          },
                          "streamingData": {"adaptiveFormats": [
                            {"itag": 140, "url": "%MEDIA%",
                             "mimeType": "audio/mp4; codecs=\\"mp4a.40.2\\"", "bitrate": 128000}
                          ]}
                        }
                        """;
                case "agevid" -> "{\"playabilityStatus\":{\"status\":\"LOGIN_REQUIRED\",\"reason\":\"Sign in to confirm your age\"}}";
                default -> "{\"playabilityStatus\":{\"status\":\"ERROR\",\"reason\":\"Video unavailable\"}}";
            };
            String mediaUrl = "http://127.0.0.1:" + exchange.getLocalAddress().getPort() + "/media/custom.m4a";
            byte[] bytes = reply.replace("%MEDIA%", mediaUrl).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        fakeYouTube.createContext("/next", exchange -> {
            byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        fakeYouTube.createContext("/media", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "audio/mp4");
            exchange.sendResponseHeaders(206, -1);
            exchange.close();
        });
        fakeYouTube.start();
        try {
            String youtubeBase = "http://127.0.0.1:" + fakeYouTube.getAddress().getPort();
            YouTubeClient youtube = new YouTubeClient(client, Duration.ofSeconds(3),
                    youtubeBase + "/player", youtubeBase + "/next");
            AppConfig config = new AppConfig(
                    "127.0.0.1", 0, tempDir.resolve("custom-youtube.db").toString(),
                    List.of(),
                    1, Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(2), 2 * 1024 * 1024,
                    "", "", false
            );
            try (SubdriverApp app = SubdriverApp.start(config, youtube)) {
                base = "http://127.0.0.1:" + app.port();
                assertEquals(201, call("POST", "/subdriver/api/auth/register",
                        node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}"), null).status());
                String admin = json(call("POST", "/subdriver/api/auth/login",
                        node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}"), null)).get("token").asText();
                Response created = call("POST", "/subdriver/api/profiles",
                        node("{\"name\":\"Kid\",\"ageTier\":\"EVERYONE\"}"), admin);
                assertEquals(201, created.status(), created.body());
                long profileId = json(created).get("id").asLong();
                Response login = call("POST", "/subdriver/api/auth/login",
                        node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\",\"profileId\":" + profileId + "}"), null);
                assertEquals(200, login.status(), login.body());
                String token = json(login).get("token").asText();

                Response video = call("GET", "/streams/abc123", null, token);
                assertEquals(200, video.status(), video.body());
                JsonNode videoJson = json(video);
                assertEquals("Custom video", videoJson.get("title").asText());
                assertEquals("Custom Channel", videoJson.get("uploader").asText());
                assertEquals(youtubeBase + "/media/custom.m4a",
                        videoJson.get("audioStreams").get(0).get("url").asText());
                assertTrue(videoJson.get("relatedStreams").isArray());
                assertTrue(video.headers().firstValue("Content-Type").orElse("").contains("application/json"));

                Response ageBlocked = call("GET", "/streams/agevid", null, token);
                assertEquals(403, ageBlocked.status(), ageBlocked.body());
                assertEquals("RESTRICTED", json(ageBlocked).get("rule").asText());

                Response missing = call("GET", "/streams/missingvid", null, token);
                assertEquals(404, missing.status(), missing.body());
                assertEquals("VIDEO_NOT_FOUND", json(missing).get("error").asText());

                Response track = call("GET", "/riff/v1/tracks/youtube_music/abc123", null, token);
                assertEquals(200, track.status(), track.body());
                assertEquals("Custom video", json(track).get("title").asText());
                assertEquals("Custom Channel", json(track).get("artist").asText());
                assertEquals(200, json(track).get("durationSeconds").asInt());

                Response stream = call("GET", "/riff/v1/stream/youtube_music/abc123", null, token);
                assertEquals(206, stream.status(), stream.body());
                assertTrue(stream.headers().firstValue("Location").isEmpty());
                assertTrue(stream.headers().firstValue("Content-Type").orElse("").contains("audio/mp4"));

                Response blockedTrack = call("GET", "/riff/v1/tracks/youtube_music/agevid", null, token);
                assertEquals(403, blockedTrack.status(), blockedTrack.body());
                assertEquals("RESTRICTED", json(blockedTrack).get("rule").asText());
            }
        } finally {
            fakeYouTube.stop(0);
        }
    }

    private static YouTubeClient unavailableYouTube() {
        return new YouTubeClient(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build(),
                Duration.ofSeconds(1), "http://127.0.0.1:1/player", "http://127.0.0.1:1/next");
    }

    @Test
    void healthCheckRejectsHtmlFrontend(@TempDir Path tempDir) throws Exception {
        HttpServer frontend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        frontend.createContext("/", exchange -> {
            byte[] bytes = "<!doctype html><title>Piped frontend</title>".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        frontend.start();
        try (Database database = Database.open(tempDir.resolve("health.db").toString())) {
            UpstreamInstanceRepository repository = new UpstreamInstanceRepository(database);
            UpstreamInstance inserted = repository.insert("Frontend", "http://127.0.0.1:" + frontend.getAddress().getPort(), 10, true);
            HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            UpstreamService service = new UpstreamService(repository, httpClient, Duration.ofSeconds(2));

            UpstreamInstance checked = service.check(inserted.id());

            assertEquals(HealthStatus.DOWN, checked.healthStatus());
            assertNotNull(checked.lastError());
            assertTrue(checked.lastError().contains("API URL"), checked.lastError());
        } finally {
            frontend.stop(0);
        }
    }

    private void runFlow(FakePiped primary, FakePiped backup) throws Exception {
        // --- Public status and the static admin dashboard -------------------------------
        Response status = call("GET", "/subdriver/api/status", null, null);
        assertEquals(200, status.status(), status.body());
        assertTrue(json(status).get("setupRequired").asBoolean());
        assertEquals("Subdriver", json(status).get("name").asText());

        HttpClient noRedirect = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpResponse<String> adminRedirect = noRedirect.send(
                HttpRequest.newBuilder(URI.create(base + "/admin")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(302, adminRedirect.statusCode());
        assertTrue(adminRedirect.headers().firstValue("Location").orElse("").endsWith("/admin/index.html"));

        HttpResponse<String> slashRedirect = noRedirect.send(
                HttpRequest.newBuilder(URI.create(base + "/admin/")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(302, slashRedirect.statusCode());
        assertTrue(slashRedirect.headers().firstValue("Location").orElse("").endsWith("/admin/index.html"));

        Response adminPage = call("GET", "/admin/index.html", null, null);
        assertEquals(200, adminPage.status(), adminPage.body());
        assertTrue(adminPage.body().contains("<title>Subdriver admin</title>"));
        assertTrue(adminPage.body().contains("id=\"setup-form\""));
        assertTrue(adminPage.headers().firstValue("Content-Type").orElse("").contains("text/html"));

        Response adminJs = call("GET", "/admin/app.js", null, null);
        assertEquals(200, adminJs.status());
        assertTrue(adminJs.body().contains("subdriver.admin.token"));

        Response adminCss = call("GET", "/admin/styles.css", null, null);
        assertEquals(200, adminCss.status());
        assertTrue(adminCss.body().contains("--navy"));
        assertTrue(!adminCss.body().contains("linear-gradient"));

        Response missingAsset = call("GET", "/admin/does-not-exist.js", null, null);
        assertEquals(404, missingAsset.status());
        assertEquals("NOT_FOUND", json(missingAsset).get("error").asText());

        // --- First-run setup, admin login, and member account --------------------------
        Response firstRegister = call("POST", "/subdriver/api/auth/register",
                node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}"), null);
        assertEquals(201, firstRegister.status(), firstRegister.body());
        JsonNode adminAccount = json(firstRegister);
        long adminId = adminAccount.get("id").asLong();
        assertEquals("ADMIN", adminAccount.get("role").asText());

        Response anonymousRegister = call("POST", "/subdriver/api/auth/register",
                node("{\"username\":\"intruder\",\"password\":\"password-123\"}"), null);
        assertEquals(401, anonymousRegister.status());
        assertEquals("UNAUTHORIZED", json(anonymousRegister).get("error").asText());

        Response adminLogin = call("POST", "/subdriver/api/auth/login",
                node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}"), null);
        assertEquals(200, adminLogin.status(), adminLogin.body());
        JsonNode adminLoginJson = json(adminLogin);
        String adminToken = adminLoginJson.get("token").asText();
        assertTrue(adminToken.startsWith("sdr_"));
        assertEquals("Bearer", adminLoginJson.get("tokenType").asText());
        assertTrue(adminLoginJson.get("profile").isNull());

        Response me = call("GET", "/subdriver/api/auth/me", null, adminToken);
        assertEquals(200, me.status());
        assertEquals("ACCOUNT", json(me).get("tokenScope").asText());
        assertTrue(json(me).get("profile").isNull());

        Response memberRegister = call("POST", "/subdriver/api/admin/accounts",
                node("{\"username\":\"sam\",\"password\":\"" + MEMBER_PASSWORD + "\",\"role\":\"MEMBER\"}"), adminToken);
        assertEquals(201, memberRegister.status(), memberRegister.body());
        assertEquals("MEMBER", json(memberRegister).get("role").asText());

        Response memberLogin = call("POST", "/subdriver/api/auth/login",
                node("{\"username\":\"sam\",\"password\":\"" + MEMBER_PASSWORD + "\"}"), null);
        assertEquals(200, memberLogin.status());
        String memberToken = json(memberLogin).get("token").asText();

        Response memberAdmin = call("GET", "/subdriver/api/admin/overview", null, memberToken);
        assertEquals(403, memberAdmin.status());
        assertEquals("ADMIN_REQUIRED", json(memberAdmin).get("error").asText());

        // --- Admin overview and upstream instance management -----------------------------
        Response overview = call("GET", "/subdriver/api/admin/overview", null, adminToken);
        assertEquals(200, overview.status(), overview.body());
        JsonNode overviewJson = json(overview);
        assertEquals(2, overviewJson.get("accountCount").asInt());
        assertEquals(0, overviewJson.get("profileCount").asInt());
        assertEquals(2, overviewJson.get("instanceCount").asInt());
        assertEquals(2, overviewJson.get("enabledInstanceCount").asInt());
        assertEquals("admin", overviewJson.get("adminUsername").asText());

        Response createInstance = call("POST", "/subdriver/api/admin/instances",
                node("{\"name\":\"Temporary\",\"baseUrl\":\"http://127.0.0.1:9/\",\"priority\":50,\"enabled\":false}"), adminToken);
        assertEquals(201, createInstance.status(), createInstance.body());
        JsonNode tempInstance = json(createInstance);
        long tempInstanceId = tempInstance.get("id").asLong();
        assertEquals("http://127.0.0.1:9", tempInstance.get("baseUrl").asText());
        assertEquals("UNKNOWN", tempInstance.get("healthStatus").asText());

        Response duplicateInstance = call("POST", "/subdriver/api/admin/instances",
                node("{\"name\":\"Duplicate\",\"baseUrl\":\"http://127.0.0.1:9\"}"), adminToken);
        assertEquals(409, duplicateInstance.status());
        assertEquals("INSTANCE_URL_TAKEN", json(duplicateInstance).get("error").asText());

        Response badInstance = call("POST", "/subdriver/api/admin/instances",
                node("{\"name\":\"Bad\",\"baseUrl\":\"ftp://example.com\"}"), adminToken);
        assertEquals(400, badInstance.status());
        assertEquals("INVALID_UPSTREAM_URL", json(badInstance).get("error").asText());

        Response patchInstance = call("PATCH", "/subdriver/api/admin/instances/" + tempInstanceId,
                node("{\"name\":\"Temporary renamed\"}"), adminToken);
        assertEquals(200, patchInstance.status(), patchInstance.body());
        assertEquals("Temporary renamed", json(patchInstance).get("name").asText());
        assertFalse(json(patchInstance).get("enabled").asBoolean());

        Response deleteInstance = call("DELETE", "/subdriver/api/admin/instances/" + tempInstanceId, null, adminToken);
        assertEquals(204, deleteInstance.status());

        Response instancesResponse = call("GET", "/subdriver/api/admin/instances", null, adminToken);
        assertEquals(200, instancesResponse.status());
        JsonNode instances = json(instancesResponse);
        assertEquals(2, instances.size());
        long primaryId = instances.get(0).get("id").asLong();
        long backupId = instances.get(1).get("id").asLong();
        assertEquals("Instance 1", instances.get(0).get("name").asText());
        assertEquals("Instance 2", instances.get(1).get("name").asText());
        assertTrue(instances.get(0).get("baseUrl").asText().equals(primary.baseUrl()));
        assertTrue(instances.get(1).get("baseUrl").asText().equals(backup.baseUrl()));

        Response primaryCheck = call("POST", "/subdriver/api/admin/instances/" + primaryId + "/check", null, adminToken);
        assertEquals(200, primaryCheck.status(), primaryCheck.body());
        JsonNode primaryHealth = json(primaryCheck);
        assertEquals("DOWN", primaryHealth.get("healthStatus").asText());
        assertNotNull(primaryHealth.get("lastCheckedAt").asText());
        assertFalse(primaryHealth.get("lastLatencyMs").isNull());
        assertTrue(primaryHealth.get("lastError").asText().contains("503"));

        Response backupCheck = call("POST", "/subdriver/api/admin/instances/" + backupId + "/check", null, adminToken);
        assertEquals(200, backupCheck.status(), backupCheck.body());
        assertEquals("UP", json(backupCheck).get("healthStatus").asText());

        Response checkAll = call("POST", "/subdriver/api/admin/instances/check", null, adminToken);
        assertEquals(200, checkAll.status(), checkAll.body());
        assertEquals(2, json(checkAll).get("instances").size());

        // --- Kid profile: PIN, blocklists, QoL switches ----------------------------------
        Response kidResponse = call("POST", "/subdriver/api/profiles", node("""
                {
                  "name": "Kid",
                  "profileType": "KID",
                  "ageTier": "EVERYONE",
                  "pin": "1234",
                  "qol": {"hideShorts": true, "hideLivestreams": true, "hideWatched": true},
                  "blockedKeywords": ["prank"],
                  "blockedChannels": ["https://www.youtube.com/channel/UCbad"]
                }
                """), adminToken);
        assertEquals(201, kidResponse.status(), kidResponse.body());
        JsonNode kid = json(kidResponse);
        long kidId = kid.get("id").asLong();
        assertEquals("Kid", kid.get("name").asText());
        assertEquals(adminId, kid.get("accountId").asLong());
        assertEquals("EVERYONE", kid.get("ageTier").asText());
        assertTrue(kid.get("pinProtected").asBoolean());
        assertFalse(kid.get("hasUpstreamToken").asBoolean());
        assertTrue(kid.get("qol").get("hideShorts").asBoolean());
        assertTrue(kid.get("qol").get("hideLivestreams").asBoolean());
        assertTrue(kid.get("qol").get("hideWatched").asBoolean());
        assertEquals("prank", kid.get("blockedKeywords").get(0).asText());
        assertEquals("https://www.youtube.com/channel/UCbad", kid.get("blockedChannels").get(0).asText());
        assertFalse(kidResponse.body().contains("1234"));
        assertFalse(kidResponse.body().contains("pinHash"));

        Response duplicateProfile = call("POST", "/subdriver/api/profiles",
                node("{\"name\":\"kid\"}"), adminToken);
        assertEquals(409, duplicateProfile.status());
        assertEquals("PROFILE_NAME_TAKEN", json(duplicateProfile).get("error").asText());

        Response noPinLogin = call("POST", "/subdriver/api/auth/login",
                node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\",\"profileId\":" + kidId + "}"), null);
        assertEquals(401, noPinLogin.status());
        assertEquals("PIN_REQUIRED", json(noPinLogin).get("error").asText());

        Response wrongPinLogin = call("POST", "/subdriver/api/auth/login",
                node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\",\"profileId\":" + kidId + ",\"pin\":\"0000\"}"), null);
        assertEquals(401, wrongPinLogin.status());
        assertEquals("INVALID_PIN", json(wrongPinLogin).get("error").asText());

        Response memberKidLogin = call("POST", "/subdriver/api/auth/login",
                node("{\"username\":\"sam\",\"password\":\"" + MEMBER_PASSWORD + "\",\"profileId\":" + kidId + ",\"pin\":\"1234\"}"), null);
        assertEquals(404, memberKidLogin.status());
        assertEquals("PROFILE_NOT_FOUND", json(memberKidLogin).get("error").asText());

        Response kidLogin = call("POST", "/subdriver/api/auth/login",
                node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\",\"profileId\":" + kidId + ",\"pin\":\"1234\",\"label\":\"Test phone\"}"), null);
        assertEquals(200, kidLogin.status(), kidLogin.body());
        JsonNode kidLoginJson = json(kidLogin);
        String kidToken = kidLoginJson.get("token").asText();
        assertNotEquals(adminToken, kidToken);
        assertEquals(kidId, kidLoginJson.get("profile").get("id").asLong());
        assertEquals("EVERYONE", kidLoginJson.get("profile").get("ageTier").asText());

        // --- Passthrough authentication and failover -------------------------------------
        Response noTokenSearch = call("GET", "/search?q=test", null, null);
        assertEquals(401, noTokenSearch.status());
        assertEquals("UNAUTHORIZED", json(noTokenSearch).get("error").asText());

        Response accountTokenSearch = call("GET", "/search?q=test", null, adminToken);
        assertEquals(401, accountTokenSearch.status());
        assertEquals("PROFILE_TOKEN_REQUIRED", json(accountTokenSearch).get("error").asText());

        Response searchResponse = call("GET", "/search?q=test&filter=all", null, kidToken);
        assertEquals(200, searchResponse.status(), searchResponse.body());
        JsonNode search = json(searchResponse);
        assertEquals(
                List.of("Allowed video", "Watched before", "Good Channel", "A playlist", "Regular video 2"),
                titles(search.get("items")),
                "watched1 has no saved progress yet, so it is still visible at this point."
        );
        assertEquals("7", searchResponse.headers().firstValue("X-Subdriver-Filtered").orElse(""));
        assertTrue(primary.hits("/search") >= 1, "The primary instance should be tried first.");
        assertTrue(backup.hits("/search") >= 1, "The backup instance should be used after the primary 503.");
        assertEquals("q=test&filter=all", backup.lastQuery("/search"));
        assertEquals("<none>", backup.lastAuth("/search"), "Local-only mode must not forward any bearer token.");

        // --- Direct stream blocking with structured reasons ------------------------------
        assertBlockedStream("blockedvid", "RESTRICTED", kidId, kidToken);
        assertBlockedStream("prankvid", "BLOCKED_KEYWORD", kidId, kidToken);
        assertBlockedStream("badchannelvid", "BLOCKED_CHANNEL", kidId, kidToken);

        Response allowedStream = call("GET", "/streams/okvid", null, kidToken);
        assertEquals(200, allowedStream.status(), allowedStream.body());
        JsonNode allowedJson = json(allowedStream);
        assertEquals("OK video", allowedJson.get("title").asText());
        assertEquals(1, allowedJson.get("relatedStreams").size());
        assertEquals("Allowed video", allowedJson.get("relatedStreams").get(0).get("title").asText());
        assertEquals("1", allowedStream.headers().firstValue("X-Subdriver-Filtered").orElse(""));
        assertEquals("<none>", backup.lastAuth("/streams/okvid"));

        // --- Cross-device progress + hiding watched items --------------------------------
        Response accountProgress = call("GET", "/subdriver/api/progress", null, adminToken);
        assertEquals(403, accountProgress.status());
        assertEquals("PROFILE_TOKEN_REQUIRED", json(accountProgress).get("error").asText());

        Response putProgress = call("PUT", "/subdriver/api/progress/watched1",
                Map.of("positionSeconds", 95, "durationSeconds", 100), kidToken);
        assertEquals(200, putProgress.status(), putProgress.body());
        JsonNode progressJson = json(putProgress);
        assertEquals("watched1", progressJson.get("videoId").asText());
        assertEquals(95, progressJson.get("positionSeconds").asInt());
        assertEquals(100, progressJson.get("durationSeconds").asInt());
        assertTrue(progressJson.get("completed").asBoolean());

        Response getProgress = call("GET", "/subdriver/api/progress/watched1", null, kidToken);
        assertEquals(200, getProgress.status());
        assertEquals(95, json(getProgress).get("positionSeconds").asInt());
        assertTrue(json(getProgress).get("completed").asBoolean());

        Response listProgress = call("GET", "/subdriver/api/progress?limit=10", null, kidToken);
        assertEquals(200, listProgress.status());
        assertEquals(kidId, json(listProgress).get("profileId").asLong());
        assertEquals(1, json(listProgress).get("items").size());

        Response badProgress = call("PUT", "/subdriver/api/progress/badvid",
                Map.of("positionSeconds", -1), kidToken);
        assertEquals(400, badProgress.status());
        assertEquals("INVALID_PROGRESS", json(badProgress).get("error").asText());

        Response feed = call("GET", "/feed", null, kidToken);
        assertEquals(200, feed.status(), feed.body());
        JsonNode feedItems = json(feed);
        assertTrue(feedItems.isArray());
        assertEquals(List.of("Allowed video"), titles(feedItems));
        assertEquals("2", feed.headers().firstValue("X-Subdriver-Filtered").orElse(""));

        // --- Channel and playlist arrays are filtered too --------------------------------
        Response channel = call("GET", "/channel/UCgood", null, kidToken);
        assertEquals(200, channel.status(), channel.body());
        assertEquals(List.of("Allowed video"), titles(json(channel).get("relatedStreams")));
        assertEquals("2", channel.headers().firstValue("X-Subdriver-Filtered").orElse(""));

        Response playlist = call("GET", "/playlists/PL1", null, kidToken);
        assertEquals(200, playlist.status(), playlist.body());
        assertEquals(List.of("Allowed video", "Regular video 2"), titles(json(playlist).get("relatedStreams")));
        assertEquals("1", playlist.headers().firstValue("X-Subdriver-Filtered").orElse(""));

        // Piped serves channel tabs under /channels/tabs as {"content": [...]}.
        Response channelTabs = call("GET", "/channels/tabs?data=abc", null, kidToken);
        assertEquals(200, channelTabs.status(), channelTabs.body());
        assertEquals(List.of("Allowed video", "Regular video 2"), titles(json(channelTabs).get("content")));
        assertEquals("2", channelTabs.headers().firstValue("X-Subdriver-Filtered").orElse(""));
        assertEquals("data=abc", backup.lastQuery("/channels/tabs"));

        // Handle-based channel URLs return the same Channel object as /channel/{id}.
        Response handleChannel = call("GET", "/@/goodhandle", null, kidToken);
        assertEquals(200, handleChannel.status(), handleChannel.body());
        assertEquals(List.of("Allowed video"), titles(json(handleChannel).get("relatedStreams")));
        assertEquals("2", handleChannel.headers().firstValue("X-Subdriver-Filtered").orElse(""));

        // RSS feeds and the other raw Piped routes must not be parsed as JSON collections.
        Response rss = call("GET", "/feed/rss?authToken=abc&filter=videos", null, kidToken);
        assertEquals(200, rss.status(), rss.body());
        assertEquals(RSS_FEED, rss.body(), "RSS feeds must pass through as XML.");
        assertTrue(rss.headers().firstValue("X-Subdriver-Filtered").isEmpty());

        Response sponsors = call("GET", "/sponsors/okvid?category=sponsor", null, kidToken);
        assertEquals(200, sponsors.status(), sponsors.body());
        assertEquals(SPONSORS_JSON, sponsors.body());
        assertTrue(sponsors.headers().firstValue("X-Subdriver-Filtered").isEmpty());

        Response clip = call("GET", "/clips/clip123", null, kidToken);
        assertEquals(200, clip.status(), clip.body());
        assertEquals("{\"videoId\":\"okvid\"}", clip.body());

        // --- Optional upstream token is forwarded only to Piped --------------------------
        Response linkToken = call("PATCH", "/subdriver/api/profiles/" + kidId,
                node("{\"upstreamToken\":\"piped-upstream-token\"}"), adminToken);
        assertEquals(200, linkToken.status(), linkToken.body());
        assertTrue(json(linkToken).get("hasUpstreamToken").asBoolean());
        assertFalse(linkToken.body().contains("piped-upstream-token"), "The upstream token must never be returned.");

        Response suggestions = call("GET", "/suggestions?query=sub", null, kidToken);
        assertEquals(200, suggestions.status(), suggestions.body());
        assertEquals(RAW_SUGGESTIONS_JSON, suggestions.body(), "Untouched responses must pass through byte-for-byte.");
        assertTrue(suggestions.headers().firstValue("X-Subdriver-Filtered").isEmpty());
        assertEquals("Bearer piped-upstream-token", backup.lastAuth("/suggestions"));
        assertNotEquals("Bearer " + kidToken, backup.lastAuth("/suggestions"));

        Response plainStream = call("GET", "/streams/plainvid", null, kidToken);
        assertEquals(200, plainStream.status(), plainStream.body());
        assertEquals(PLAIN_STREAM_JSON, plainStream.body(), "An inspected stream with no removed items keeps its original bytes.");
        assertTrue(plainStream.headers().firstValue("X-Subdriver-Filtered").isEmpty());
        assertEquals("Bearer piped-upstream-token", backup.lastAuth("/streams/plainvid"));

        Response clearToken = call("PATCH", "/subdriver/api/profiles/" + kidId,
                node("{\"upstreamToken\":\"\"}"), adminToken);
        assertEquals(200, clearToken.status(), clearToken.body());
        assertFalse(json(clearToken).get("hasUpstreamToken").asBoolean());
        Response localSuggestions = call("GET", "/suggestions?query=sub", null, kidToken);
        assertEquals(200, localSuggestions.status());
        assertEquals("<none>", backup.lastAuth("/suggestions"));

        // --- Policy changes apply on the next request with the same token ----------------
        Response relaxProfile = call("PATCH", "/subdriver/api/profiles/" + kidId, node("""
                {
                  "ageTier": "UNRESTRICTED_18",
                  "qol": {"hideWatched": false},
                  "blockedKeywords": [],
                  "blockedChannels": []
                }
                """), adminToken);
        assertEquals(200, relaxProfile.status(), relaxProfile.body());
        JsonNode relaxed = json(relaxProfile);
        assertEquals("UNRESTRICTED_18", relaxed.get("ageTier").asText());
        assertTrue(relaxed.get("qol").get("hideShorts").asBoolean());
        assertTrue(relaxed.get("qol").get("hideLivestreams").asBoolean());
        assertFalse(relaxed.get("qol").get("hideWatched").asBoolean());
        assertEquals(0, relaxed.get("blockedKeywords").size());
        assertEquals(0, relaxed.get("blockedChannels").size());

        Response previouslyBlocked = call("GET", "/streams/blockedvid", null, kidToken);
        assertEquals(200, previouslyBlocked.status(), previouslyBlocked.body());
        assertEquals("Age gated movie", json(previouslyBlocked).get("title").asText());

        Response searchAfterRelax = call("GET", "/search?q=test&filter=all", null, kidToken);
        assertEquals(200, searchAfterRelax.status(), searchAfterRelax.body());
        List<String> relaxedTitles = titles(json(searchAfterRelax).get("items"));
        assertEquals(10, relaxedTitles.size());
        assertTrue(relaxedTitles.contains("Restricted video"));
        assertTrue(relaxedTitles.contains("Watched before"));
        assertTrue(relaxedTitles.contains("Bad Channel"));
        assertFalse(relaxedTitles.contains("Quick clip"));
        assertFalse(relaxedTitles.contains("Live now"));
        assertEquals("2", searchAfterRelax.headers().firstValue("X-Subdriver-Filtered").orElse(""));

        // --- PIN replace, clear, and profile-token restrictions --------------------------
        Response changePin = call("PATCH", "/subdriver/api/profiles/" + kidId,
                node("{\"pin\":\"5678\"}"), adminToken);
        assertEquals(200, changePin.status(), changePin.body());
        assertTrue(json(changePin).get("pinProtected").asBoolean());

        Response oldPin = call("POST", "/subdriver/api/auth/login",
                node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\",\"profileId\":" + kidId + ",\"pin\":\"1234\"}"), null);
        assertEquals(401, oldPin.status());
        assertEquals("INVALID_PIN", json(oldPin).get("error").asText());

        Response newPin = call("POST", "/subdriver/api/auth/login",
                node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\",\"profileId\":" + kidId + ",\"pin\":\"5678\"}"), null);
        assertEquals(200, newPin.status(), newPin.body());
        String secondKidToken = json(newPin).get("token").asText();

        Response clearPin = call("PATCH", "/subdriver/api/profiles/" + kidId,
                node("{\"pin\":\"\"}"), adminToken);
        assertEquals(200, clearPin.status(), clearPin.body());
        assertFalse(json(clearPin).get("pinProtected").asBoolean());

        Response openProfile = call("POST", "/subdriver/api/auth/login",
                node("{\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\",\"profileId\":" + kidId + "}"), null);
        assertEquals(200, openProfile.status(), openProfile.body());
        String thirdKidToken = json(openProfile).get("token").asText();
        assertNotEquals(secondKidToken, thirdKidToken);

        Response patchWithProfileToken = call("PATCH", "/subdriver/api/profiles/" + kidId,
                node("{\"name\":\"Hacked\"}"), thirdKidToken);
        assertEquals(403, patchWithProfileToken.status());
        assertEquals("ACCOUNT_TOKEN_REQUIRED", json(patchWithProfileToken).get("error").asText());

        Response createWithProfileToken = call("POST", "/subdriver/api/profiles",
                node("{\"name\":\"Another\"}"), thirdKidToken);
        assertEquals(403, createWithProfileToken.status());
        assertEquals("ACCOUNT_TOKEN_REQUIRED", json(createWithProfileToken).get("error").asText());

        Response adminWithProfileToken = call("GET", "/subdriver/api/admin/overview", null, thirdKidToken);
        assertEquals(403, adminWithProfileToken.status());
        assertEquals("ADMIN_REQUIRED", json(adminWithProfileToken).get("error").asText());

        Response ownProfileList = call("GET", "/subdriver/api/profiles", null, thirdKidToken);
        assertEquals(200, ownProfileList.status());
        assertEquals(1, json(ownProfileList).size());
        assertEquals(kidId, json(ownProfileList).get(0).get("id").asLong());

        Response memberProfileList = call("GET", "/subdriver/api/profiles", null, memberToken);
        assertEquals(200, memberProfileList.status());
        assertEquals(0, json(memberProfileList).size());

        // --- Logout, deletion, and token revocation --------------------------------------
        Response logoutKid = call("POST", "/subdriver/api/auth/logout", null, thirdKidToken);
        assertEquals(204, logoutKid.status());
        Response afterLogout = call("GET", "/search", null, thirdKidToken);
        assertEquals(401, afterLogout.status());
        assertEquals("UNAUTHORIZED", json(afterLogout).get("error").asText());

        Response deleteProfile = call("DELETE", "/subdriver/api/profiles/" + kidId, null, adminToken);
        assertEquals(204, deleteProfile.status());
        Response deletedProfile = call("GET", "/subdriver/api/profiles/" + kidId, null, adminToken);
        assertEquals(404, deletedProfile.status());
        assertEquals("PROFILE_NOT_FOUND", json(deletedProfile).get("error").asText());

        Response tokenForDeletedProfile = call("GET", "/subdriver/api/auth/me", null, secondKidToken);
        assertEquals(401, tokenForDeletedProfile.status());
        assertEquals("UNAUTHORIZED", json(tokenForDeletedProfile).get("error").asText());

        Response logoutAdmin = call("POST", "/subdriver/api/auth/logout", null, adminToken);
        assertEquals(204, logoutAdmin.status());
        Response afterAdminLogout = call("GET", "/subdriver/api/auth/me", null, adminToken);
        assertEquals(401, afterAdminLogout.status());
    }

    private void assertBlockedStream(String videoId, String expectedRule, long kidId, String kidToken) throws Exception {
        Response response = call("GET", "/streams/" + videoId, null, kidToken);
        assertEquals(403, response.status(), response.body());
        JsonNode body = json(response);
        assertEquals("AGE_RESTRICTED", body.get("error").asText());
        assertEquals(videoId, body.get("videoId").asText());
        assertEquals(kidId, body.get("profileId").asLong());
        assertEquals("EVERYONE", body.get("ageTier").asText());
        assertEquals(expectedRule, body.get("rule").asText());
        assertFalse(body.get("reason").asText().isBlank());
        assertTrue(body.get("message").asText().contains("Kid"));
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
    }

    private Response call(String method, String path, Object body, String token) throws Exception {
        return call(method, path, body, token, Map.of());
    }

    private Response call(String method, String path, Object body, String token,
                          Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json");
        headers.forEach(builder::header);
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8));
        }
        HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Response(response.statusCode(), response.headers(), response.body());
    }

    private static JsonNode json(Response response) {
        return node(response.body());
    }

    private static JsonNode node(String rawJson) {
        try {
            return Json.MAPPER.readTree(rawJson);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Bad test JSON", e);
        }
    }

    private static List<String> titles(JsonNode array) {
        List<String> titles = new ArrayList<>();
        for (JsonNode item : array) {
            JsonNode value = item.hasNonNull("title") ? item.get("title") : item.get("name");
            titles.add(value == null ? "" : value.asText());
        }
        return titles;
    }

    private record Response(int status, HttpHeaders headers, String body) {
    }

    /**
     * Minimal fake Piped API. "Unavailable" instances answer every path with 503.
     * Healthy instances return enough Piped-shaped JSON to exercise every filter path.
     */
    private static final class FakePiped implements AutoCloseable {
        private final HttpServer server;
        private final boolean unavailable;
        private final Map<String, List<String>> authByPath = new ConcurrentHashMap<>();
        private final Map<String, List<String>> queryByPath = new ConcurrentHashMap<>();

        FakePiped(boolean unavailable) throws IOException {
            this.unavailable = unavailable;
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext("/", this::handle);
            this.server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        int hits(String path) {
            return authByPath.getOrDefault(path, List.of()).size();
        }

        String lastAuth(String path) {
            List<String> values = authByPath.get(path);
            return values == null || values.isEmpty() ? null : values.get(values.size() - 1);
        }

        String lastQuery(String path) {
            List<String> values = queryByPath.get(path);
            return values == null || values.isEmpty() ? null : values.get(values.size() - 1);
        }

        private void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getRawPath();
            String query = exchange.getRequestURI().getRawQuery();
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            authByPath.computeIfAbsent(path, key -> new CopyOnWriteArrayList<>())
                    .add(authorization == null ? "<none>" : authorization);
            queryByPath.computeIfAbsent(path, key -> new CopyOnWriteArrayList<>())
                    .add(query == null ? "" : query);

            if (unavailable) {
                respond(exchange, 503, "{\"error\":\"upstream_down\"}", "application/json");
                return;
            }

            switch (path) {
                case "/healthcheck" -> respond(exchange, 200, "OK", "text/plain");
                case "/suggestions" -> respond(exchange, 200, RAW_SUGGESTIONS_JSON, "application/json");
                case "/search" -> respond(exchange, 200,
                        query != null && query.contains("filter=music_songs") ? MUSIC_SEARCH_JSON : SEARCH_JSON,
                        "application/json");
                case "/feed" -> respond(exchange, 200, FEED_JSON, "application/json");
                case "/channel/UCgood" -> respond(exchange, 200, CHANNEL_JSON, "application/json");
                case "/playlists/PL1" -> respond(exchange, 200, PLAYLIST_JSON, "application/json");
                case "/channels/tabs" -> respond(exchange, 200, CHANNEL_TABS_JSON, "application/json");
                case "/@/goodhandle" -> respond(exchange, 200, CHANNEL_JSON, "application/json");
                case "/feed/rss" -> respond(exchange, 200, RSS_FEED, "application/atom+xml");
                case "/sponsors/okvid" -> respond(exchange, 200, SPONSORS_JSON, "application/json");
                case "/clips/clip123" -> respond(exchange, 200, "{\"videoId\":\"okvid\"}", "application/json");
                case "/streams/okvid" -> respond(exchange, 200, OK_STREAM_JSON, "application/json");
                case "/streams/song111" -> respond(exchange, 200,
                        "{\"title\":\"Allowed tune\",\"uploader\":\"Good Artist\",\"duration\":200,\"audioStreams\":[{\"url\":\""
                                + baseUrl() + "/media/stream.mp3\",\"bitrate\":160}]}",
                        "application/json");
                case "/media/stream.mp3" -> {
                    byte[] audio = "fake-audio".getBytes(StandardCharsets.UTF_8);
                    String range = exchange.getRequestHeaders().getFirst("Range");
                    exchange.getResponseHeaders().set("Content-Type", "audio/mpeg");
                    exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                    if ("bytes=0-3".equals(range)) {
                        exchange.getResponseHeaders().set("Content-Range", "bytes 0-3/" + audio.length);
                        exchange.sendResponseHeaders(206, 4);
                        try (OutputStream output = exchange.getResponseBody()) {
                            output.write(audio, 0, 4);
                        }
                    } else {
                        exchange.sendResponseHeaders(200, audio.length);
                        try (OutputStream output = exchange.getResponseBody()) {
                            output.write(audio);
                        }
                    }
                }
                case "/streams/short111" -> respond(exchange, 200,
                        "{\"title\":\"Short tune\",\"uploader\":\"Good Artist\",\"duration\":30,\"audioStreams\":[{\"url\":\"https://audio.example/short.mp3\",\"bitrate\":128}]}",
                        "application/json");
                case "/streams/plainvid" -> respond(exchange, 200, PLAIN_STREAM_JSON, "application/json");
                case "/streams/blockedvid" -> respond(exchange, 200,
                        "{\"title\":\"Age gated movie\",\"uploader\":\"Fine Channel\",\"uploaderUrl\":\"/channel/UCfine\",\"duration\":300,\"restricted\":true}",
                        "application/json");
                case "/streams/prankvid" -> respond(exchange, 200,
                        "{\"title\":\"Epic prank\",\"uploader\":\"Fine Channel\",\"uploaderUrl\":\"/channel/UCfine\",\"duration\":300}",
                        "application/json");
                case "/streams/badchannelvid" -> respond(exchange, 200,
                        "{\"title\":\"Normal title\",\"uploader\":\"Bad Channel\",\"uploaderUrl\":\"/channel/UCbad\",\"duration\":300}",
                        "application/json");
                default -> respond(exchange, 404, "{\"error\":\"not_found\"}", "application/json");
            }
        }

        private static void respond(HttpExchange exchange, int status, String body, String contentType) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Cache-Control", "public, max-age=30");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }

        private static final String SEARCH_JSON = """
                {"items":[
                  {"type":"stream","url":"/watch?v=allowed1","title":"Allowed video","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300},
                  {"type":"stream","url":"/watch?v=restrict1","title":"Restricted video","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300,"restricted":true},
                  {"type":"stream","url":"/watch?v=prank111","title":"Prank compilation","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300},
                  {"type":"stream","url":"/watch?v=badchan1","title":"Normal title","uploaderName":"Bad Channel","uploaderUrl":"/channel/UCbad","duration":300},
                  {"type":"stream","url":"/watch?v=watched1","title":"Watched before","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300},
                  {"type":"stream","url":"/watch?v=short111","title":"Quick clip","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":30,"isShort":true},
                  {"type":"stream","url":"/watch?v=live111","title":"Live now","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":-1,"live":true},
                  {"type":"stream","url":"/watch?v=mature11","title":"Mature thing","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300,"category":"Mature"},
                  {"type":"channel","url":"/channel/UCgood","name":"Good Channel","description":"A channel"},
                  {"type":"channel","url":"/channel/UCbad","name":"Bad Channel","description":"A channel"},
                  {"type":"playlist","url":"/playlist?list=PL1","name":"A playlist","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood"},
                  {"type":"stream","url":"/watch?v=regular2","title":"Regular video 2","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300}
                ]}
                """;

        private static final String MUSIC_SEARCH_JSON = """
                {"items":[
                  {"type":"stream","url":"/watch?v=song111","title":"Allowed tune","uploaderName":"Good Artist","duration":200},
                  {"type":"stream","url":"/watch?v=short111","title":"Short tune","uploaderName":"Good Artist","duration":30}
                ]}
                """;

        private static final String FEED_JSON = """
                [
                  {"type":"stream","url":"/watch?v=allowed1","title":"Allowed video","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300},
                  {"type":"stream","url":"/watch?v=watched1","title":"Watched before","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300},
                  {"type":"stream","url":"/watch?v=restrict1","title":"Restricted video","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300,"restricted":true}
                ]
                """;

        private static final String CHANNEL_JSON = """
                {"name":"Good Channel","relatedStreams":[
                  {"type":"stream","url":"/watch?v=allowed1","title":"Allowed video","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300},
                  {"type":"stream","url":"/watch?v=restrict1","title":"Restricted video","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300,"restricted":true},
                  {"type":"stream","url":"/watch?v=short111","title":"Quick clip","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":30,"isShort":true}
                ]}
                """;

        private static final String PLAYLIST_JSON = """
                {"name":"A playlist","uploader":"Good Channel","uploaderUrl":"/channel/UCgood","relatedStreams":[
                  {"type":"stream","url":"/watch?v=allowed1","title":"Allowed video","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300},
                  {"type":"stream","url":"/watch?v=badchan1","title":"Normal title","uploaderName":"Bad Channel","uploaderUrl":"/channel/UCbad","duration":300},
                  {"type":"stream","url":"/watch?v=regular2","title":"Regular video 2","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300}
                ]}
                """;

        private static final String CHANNEL_TABS_JSON = """
                {"content":[
                  {"type":"stream","url":"/watch?v=allowed1","title":"Allowed video","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300},
                  {"type":"stream","url":"/watch?v=restrict1","title":"Restricted video","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300,"restricted":true},
                  {"type":"stream","url":"/watch?v=badchan1","title":"Normal title","uploaderName":"Bad Channel","uploaderUrl":"/channel/UCbad","duration":300},
                  {"type":"stream","url":"/watch?v=regular2","title":"Regular video 2","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300}
                ],"nextpage":null}
                """;

        private static final String OK_STREAM_JSON = """
                {"title":"OK video","uploader":"Good Channel","uploaderUrl":"/channel/UCgood","category":"Education","duration":300,"isShort":false,"relatedStreams":[
                  {"type":"stream","url":"/watch?v=allowed1","title":"Allowed video","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300},
                  {"type":"stream","url":"/watch?v=restrict1","title":"Restricted video","uploaderName":"Good Channel","uploaderUrl":"/channel/UCgood","duration":300,"restricted":true}
                ]}
                """;
    }
}
