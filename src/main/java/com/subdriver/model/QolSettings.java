package com.subdriver.model;

/** Per-profile feed cleanup switches. */
public record QolSettings(boolean hideShorts, boolean hideLivestreams, boolean hideWatched) {
    public static final QolSettings DEFAULTS = new QolSettings(false, false, false);
}
