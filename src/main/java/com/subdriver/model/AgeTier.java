package com.subdriver.model;

/**
 * Built-in age rules. Blocklists are configured per profile and apply on top of these rules.
 */
public enum AgeTier {
    EVERYONE(0, true, true, true, true),
    TEEN_13(1, true, true, false, false),
    MATURE_16(2, true, false, false, false),
    UNRESTRICTED_18(3, false, false, false, false);

    private final int rank;
    private final boolean blocksRestricted;
    private final boolean blocksMatureCategories;
    private final boolean blocksShorts;
    private final boolean blocksLivestreams;

    AgeTier(int rank, boolean blocksRestricted, boolean blocksMatureCategories,
            boolean blocksShorts, boolean blocksLivestreams) {
        this.rank = rank;
        this.blocksRestricted = blocksRestricted;
        this.blocksMatureCategories = blocksMatureCategories;
        this.blocksShorts = blocksShorts;
        this.blocksLivestreams = blocksLivestreams;
    }

    public int rank() {
        return rank;
    }

    public boolean blocksRestricted() {
        return blocksRestricted;
    }

    public boolean blocksMatureCategories() {
        return blocksMatureCategories;
    }

    public boolean blocksShorts() {
        return blocksShorts;
    }

    public boolean blocksLivestreams() {
        return blocksLivestreams;
    }
}
