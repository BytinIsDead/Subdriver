package com.subdriver.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.subdriver.model.AgeTier;

/**
 * Evaluates one Piped video or channel item against a profile's age tier and blocklists.
 * This class is pure: it does no I/O and has no dependency on Javalin.
 */
public final class AgeRatingFilter {

    public boolean needsInspection(ProfilePolicy policy) {
        return policy.ageTier() != AgeTier.UNRESTRICTED_18
                || !policy.blockedKeywords().isEmpty()
                || !policy.blockedChannels().isEmpty();
    }

    /** Checks a video item from a collection, or a full {@code /streams/{id}} response. */
    public Decision inspectVideo(JsonNode video, ProfilePolicy policy) {
        if (video == null || !video.isObject()) {
            return Decision.allow();
        }

        for (String candidate : VideoMetadata.channelCandidates(video)) {
            if (policy.blockedChannels().contains(candidate)) {
                return Decision.block("BLOCKED_CHANNEL", "Channel matches blocked channel '" + candidate + "'.");
            }
        }

        String haystack = VideoMetadata.keywordHaystack(video);
        for (String keyword : policy.blockedKeywords()) {
            if (!keyword.isEmpty() && haystack.contains(keyword)) {
                return Decision.block("BLOCKED_KEYWORD", "Title, description, or tags match blocked keyword '" + keyword + "'.");
            }
        }

        AgeTier tier = policy.ageTier();
        if (tier.blocksRestricted() && VideoMetadata.isRestricted(video)) {
            return Decision.block("RESTRICTED", "Video is age-restricted and tier " + tier.name() + " blocks it.");
        }

        if (tier.blocksMatureCategories() && VideoMetadata.isMatureCategory(video)) {
            String category = VideoMetadata.category(video);
            return Decision.block("MATURE_CATEGORY", "Category '" + category + "' is blocked by tier " + tier.name() + ".");
        }

        if (tier.blocksShorts() && VideoMetadata.isShortByDuration(video)) {
            return Decision.block("SHORTS", "Shorts and videos of 60 seconds or less are blocked by tier " + tier.name() + ".");
        }

        if (tier.blocksLivestreams() && VideoMetadata.isLivestream(video)) {
            return Decision.block("LIVESTREAM", "Livestreams are blocked by tier " + tier.name() + ".");
        }

        return Decision.allow();
    }

    /** Checks a channel result (for example, a channel item in search results). */
    public Decision inspectChannel(JsonNode channel, ProfilePolicy policy) {
        if (channel == null || !channel.isObject()) {
            return Decision.allow();
        }
        for (String candidate : VideoMetadata.channelCandidates(channel)) {
            if (policy.blockedChannels().contains(candidate)) {
                return Decision.block("BLOCKED_CHANNEL", "Channel matches blocked channel '" + candidate + "'.");
            }
        }
        String haystack = VideoMetadata.keywordHaystack(channel);
        for (String keyword : policy.blockedKeywords()) {
            if (!keyword.isEmpty() && haystack.contains(keyword)) {
                return Decision.block("BLOCKED_KEYWORD", "Channel name or description matches blocked keyword '" + keyword + "'.");
            }
        }
        return Decision.allow();
    }

    public record Decision(boolean allowed, String rule, String reason) {
        public static Decision allow() {
            return new Decision(true, null, null);
        }

        public static Decision block(String rule, String reason) {
            return new Decision(false, rule, reason);
        }
    }
}
