package com.subdriver.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.subdriver.model.AgeTier;
import com.subdriver.util.Json;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgeRatingFilterTest {
    private final AgeRatingFilter filter = new AgeRatingFilter();

    @Test
    void restrictedFlagRespectsAgeTiers() throws Exception {
        JsonNode video = Json.MAPPER.readTree("""
                {"title":"Age gated film","uploader":"Fine Channel","uploaderUrl":"/channel/UCfine","duration":7200,"restricted":true}
                """);

        assertEquals("RESTRICTED", filter.inspectVideo(video, policy(AgeTier.EVERYONE)).rule());
        assertEquals("RESTRICTED", filter.inspectVideo(video, policy(AgeTier.TEEN_13)).rule());
        assertEquals("RESTRICTED", filter.inspectVideo(video, policy(AgeTier.MATURE_16)).rule());
        assertTrue(filter.inspectVideo(video, policy(AgeTier.UNRESTRICTED_18)).allowed());
    }

    @Test
    void matureCategoryIsBlockedBelowMature16() throws Exception {
        JsonNode video = Json.MAPPER.readTree("""
                {"title":"Mature category video","uploader":"Fine Channel","uploaderUrl":"/channel/UCfine","duration":900,"category":"Mature"}
                """);
        assertEquals("MATURE_CATEGORY", filter.inspectVideo(video, policy(AgeTier.EVERYONE)).rule());
        assertEquals("MATURE_CATEGORY", filter.inspectVideo(video, policy(AgeTier.TEEN_13)).rule());
        assertTrue(filter.inspectVideo(video, policy(AgeTier.MATURE_16)).allowed());
        assertTrue(filter.inspectVideo(video, policy(AgeTier.UNRESTRICTED_18)).allowed());

        JsonNode education = Json.MAPPER.readTree("""
                {"title":"How engines work","uploader":"Fine Channel","uploaderUrl":"/channel/UCfine","duration":900,"category":"Education"}
                """);
        assertTrue(filter.inspectVideo(education, policy(AgeTier.EVERYONE)).allowed());
    }

    @Test
    void shortsAndLivestreamsAreBlockedOnlyForEveryone() throws Exception {
        JsonNode shortByDuration = Json.MAPPER.readTree("""
                {"title":"Quick clip","uploader":"Fine Channel","uploaderUrl":"/channel/UCfine","duration":42}
                """);
        JsonNode shortByFlag = Json.MAPPER.readTree("""
                {"title":"Flagged clip","uploader":"Fine Channel","uploaderUrl":"/channel/UCfine","duration":600,"isShort":true}
                """);
        JsonNode live = Json.MAPPER.readTree("""
                {"title":"Live now","uploader":"Fine Channel","uploaderUrl":"/channel/UCfine","duration":-1,"live":true}
                """);
        JsonNode normal = Json.MAPPER.readTree("""
                {"title":"Normal video","uploader":"Fine Channel","uploaderUrl":"/channel/UCfine","duration":601}
                """);

        assertEquals("SHORTS", filter.inspectVideo(shortByDuration, policy(AgeTier.EVERYONE)).rule());
        assertEquals("SHORTS", filter.inspectVideo(shortByFlag, policy(AgeTier.EVERYONE)).rule());
        assertEquals("LIVESTREAM", filter.inspectVideo(live, policy(AgeTier.EVERYONE)).rule());
        assertTrue(filter.inspectVideo(normal, policy(AgeTier.EVERYONE)).allowed());

        assertTrue(filter.inspectVideo(shortByDuration, policy(AgeTier.TEEN_13)).allowed());
        assertTrue(filter.inspectVideo(shortByFlag, policy(AgeTier.TEEN_13)).allowed());
        assertTrue(filter.inspectVideo(live, policy(AgeTier.TEEN_13)).allowed());
    }

    @Test
    void keywordBlocklistMatchesTitleDescriptionTagsAndCategoryIgnoringCase() throws Exception {
        ProfilePolicy policy = new ProfilePolicy(
                1L, "Kid", AgeTier.UNRESTRICTED_18,
                Set.of(VideoMetadata.normalizeKeyword("PRANK"), VideoMetadata.normalizeKeyword("spoiler"), VideoMetadata.normalizeKeyword("spooky")),
                Set.of()
        );

        JsonNode title = Json.MAPPER.readTree("{\"title\":\"Epic Prank Gone Wrong\",\"duration\":300}");
        JsonNode description = Json.MAPPER.readTree("{\"title\":\"Review\",\"description\":\"Major SPOILER inside\",\"duration\":300}");
        JsonNode tags = Json.MAPPER.readTree("{\"title\":\"Short film\",\"tags\":[\"cinema\",\"Spooky\"],\"duration\":300}");
        JsonNode safe = Json.MAPPER.readTree("{\"title\":\"Science class\",\"description\":\"No matches here\",\"tags\":[\"education\"],\"duration\":300}");

        assertEquals("BLOCKED_KEYWORD", filter.inspectVideo(title, policy).rule());
        assertEquals("BLOCKED_KEYWORD", filter.inspectVideo(description, policy).rule());
        assertEquals("BLOCKED_KEYWORD", filter.inspectVideo(tags, policy).rule());
        assertTrue(filter.inspectVideo(safe, policy).allowed());
    }

    @Test
    void channelBlocklistMatchesIdNameAndNormalizedUrls() throws Exception {
        ProfilePolicy policy = new ProfilePolicy(
                1L, "Kid", AgeTier.UNRESTRICTED_18,
                Set.of(),
                Set.of(
                        VideoMetadata.normalizeChannel("https://www.youtube.com/channel/UCbad"),
                        VideoMetadata.normalizeChannel("Another Channel")
                )
        );

        assertEquals("ucbad", VideoMetadata.normalizeChannel("https://www.youtube.com/channel/UCbad/"));
        assertEquals("handle", VideoMetadata.normalizeChannel("https://www.youtube.com/@Handle"));
        assertEquals("another channel", VideoMetadata.normalizeChannel("  Another   Channel  "));

        JsonNode byId = Json.MAPPER.readTree("""
                {"type":"stream","title":"Normal","url":"/watch?v=abc123","uploaderUrl":"/channel/UCbad","uploaderName":"Innocent Name","duration":300}
                """);
        JsonNode byName = Json.MAPPER.readTree("""
                {"type":"stream","title":"Normal","url":"/watch?v=def456","uploaderUrl":"/channel/UCgood","uploaderName":"Another Channel","duration":300}
                """);
        JsonNode safe = Json.MAPPER.readTree("""
                {"type":"stream","title":"Normal","url":"/watch?v=ghi789","uploaderUrl":"/channel/UCgood","uploaderName":"Good Channel","duration":300}
                """);
        JsonNode channelResult = Json.MAPPER.readTree("""
                {"type":"channel","url":"/channel/UCbad","name":"Innocent Name","description":"A channel"}
                """);

        assertEquals("BLOCKED_CHANNEL", filter.inspectVideo(byId, policy).rule());
        assertEquals("BLOCKED_CHANNEL", filter.inspectVideo(byName, policy).rule());
        assertTrue(filter.inspectVideo(safe, policy).allowed());
        assertEquals("BLOCKED_CHANNEL", filter.inspectChannel(channelResult, policy).rule());
    }

    @Test
    void qolFilterHidesShortsLivestreamsAndWatchedVideos() throws Exception {
        QolFilter qolFilter = new QolFilter();
        JsonNode shortItem = Json.MAPPER.readTree("""
                {"type":"stream","url":"/watch?v=short1","isShort":true,"duration":30}
                """);
        JsonNode liveItem = Json.MAPPER.readTree("""
                {"type":"stream","url":"/watch?v=live01","duration":-1,"live":true}
                """);
        JsonNode watchedItem = Json.MAPPER.readTree("""
                {"type":"stream","url":"/watch?v=watched1","duration":600}
                """);

        assertTrue(qolFilter.shouldHide(shortItem, new com.subdriver.model.QolSettings(true, false, false), Set.of()));
        assertFalse(qolFilter.shouldHide(shortItem, new com.subdriver.model.QolSettings(false, false, false), Set.of()));
        assertTrue(qolFilter.shouldHide(liveItem, new com.subdriver.model.QolSettings(false, true, false), Set.of()));
        assertTrue(qolFilter.shouldHide(watchedItem, new com.subdriver.model.QolSettings(false, false, true), Set.of("watched1")));
        assertFalse(qolFilter.shouldHide(watchedItem, new com.subdriver.model.QolSettings(false, false, true), Set.of("other")));
    }

    private static ProfilePolicy policy(AgeTier tier) {
        return new ProfilePolicy(1L, "Test", tier, Set.of(), Set.of());
    }
}
