package com.subdriver.model;

/** One upstream Piped API base URL and its last known health. */
public record UpstreamInstance(
        long id,
        String name,
        String baseUrl,
        int priority,
        boolean enabled,
        HealthStatus healthStatus,
        String lastCheckedAt,
        Long lastLatencyMs,
        String lastError,
        String createdAt,
        String updatedAt
) {
}
