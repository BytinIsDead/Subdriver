package com.subdriver.model;

/** Resume state for one video in one profile. */
public record WatchProgress(
        String videoId,
        long positionSeconds,
        long durationSeconds,
        boolean completed,
        String updatedAt
) {
}
