package com.subdriver.service;

import com.subdriver.model.AgeTier;

import java.util.Set;

/**
 * Effective content policy for one profile. Keywords and channels are already normalized.
 */
public record ProfilePolicy(
        long profileId,
        String profileName,
        AgeTier ageTier,
        Set<String> blockedKeywords,
        Set<String> blockedChannels
) {
    public ProfilePolicy {
        blockedKeywords = blockedKeywords == null ? Set.of() : Set.copyOf(blockedKeywords);
        blockedChannels = blockedChannels == null ? Set.of() : Set.copyOf(blockedChannels);
    }
}
