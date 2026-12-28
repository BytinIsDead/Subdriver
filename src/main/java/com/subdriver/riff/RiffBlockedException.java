package com.subdriver.riff;

import com.subdriver.model.AgeTier;
import com.subdriver.service.AgeRatingFilter;

/** A direct track request that the profile policy blocked. */
public final class RiffBlockedException extends RuntimeException {
    private final String source;
    private final String id;
    private final long profileId;
    private final String profileName;
    private final AgeTier ageTier;
    private final AgeRatingFilter.Decision decision;

    public RiffBlockedException(String source, String id, long profileId, String profileName,
                                AgeTier ageTier, AgeRatingFilter.Decision decision) {
        super("This track is not allowed for profile '" + profileName + "'.");
        this.source = source;
        this.id = id;
        this.profileId = profileId;
        this.profileName = profileName;
        this.ageTier = ageTier;
        this.decision = decision;
    }

    public String source() {
        return source;
    }

    public String id() {
        return id;
    }

    public long profileId() {
        return profileId;
    }

    public String profileName() {
        return profileName;
    }

    public AgeTier ageTier() {
        return ageTier;
    }

    public AgeRatingFilter.Decision decision() {
        return decision;
    }
}
