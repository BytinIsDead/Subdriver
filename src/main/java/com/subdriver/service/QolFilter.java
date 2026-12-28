package com.subdriver.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.subdriver.model.QolSettings;

import java.util.Set;

/**
 * Applies per-profile feed cleanup switches to one video item.
 */
public final class QolFilter {

    public boolean shouldHide(JsonNode video, QolSettings qol, Set<String> watchedVideoIds) {
        if (qol.hideShorts() && VideoMetadata.isShort(video)) {
            return true;
        }
        if (qol.hideLivestreams() && VideoMetadata.isLivestream(video)) {
            return true;
        }
        if (qol.hideWatched() && watchedVideoIds != null && !watchedVideoIds.isEmpty()) {
            String videoId = VideoMetadata.videoId(video);
            return videoId != null && watchedVideoIds.contains(videoId);
        }
        return false;
    }
}
