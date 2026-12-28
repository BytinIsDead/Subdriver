package com.subdriver.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Runtime configuration. Values come from environment variables, with safe defaults.
 */
public record AppConfig(
        String host,
        int port,
        String databasePath,
        List<String> upstreamUrls,
        int tokenTtlDays,
        Duration upstreamConnectTimeout,
        Duration upstreamRequestTimeout,
        Duration healthCheckTimeout,
        int maxRequestSizeBytes,
        String soundCloudClientId,
        String soundCloudClientSecret,
        boolean mdnsEnabled
) {
    public static final String NAME = "Subdriver";
    public static final String VERSION = "0.1.0";

    public AppConfig {
        upstreamUrls = upstreamUrls == null ? List.of() : List.copyOf(upstreamUrls);
    }

    public static AppConfig fromEnv() {
        String host = env("SUBDRIVER_HOST", "0.0.0.0");
        int port = intEnv("SUBDRIVER_PORT", 8080, 0, 65535);
        String databasePath = env("SUBDRIVER_DB_PATH", Path.of("data", "subdriver.db").toString());
        String rawUrls = env("SUBDRIVER_UPSTREAM_URLS", "");
        List<String> upstreamUrls = Arrays.stream(rawUrls.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .toList();
        int tokenTtlDays = intEnv("SUBDRIVER_TOKEN_TTL_DAYS", 30, 1, 3650);
        int connectTimeout = intEnv("SUBDRIVER_UPSTREAM_CONNECT_TIMEOUT_SECONDS", 5, 1, 120);
        int requestTimeout = intEnv("SUBDRIVER_UPSTREAM_REQUEST_TIMEOUT_SECONDS", 20, 1, 600);
        int healthTimeout = intEnv("SUBDRIVER_HEALTH_CHECK_TIMEOUT_SECONDS", 5, 1, 120);
        int maxRequestSize = intEnv("SUBDRIVER_MAX_REQUEST_BYTES", 2 * 1024 * 1024, 1024, 128 * 1024 * 1024);
        String soundCloudClientId = env("RIFF_SOUNDCLOUD_CLIENT_ID", "");
        String soundCloudClientSecret = env("RIFF_SOUNDCLOUD_CLIENT_SECRET", "");
        boolean mdnsEnabled = boolEnv("SUBDRIVER_MDNS_ENABLED", true);

        return new AppConfig(
                host,
                port,
                databasePath,
                upstreamUrls,
                tokenTtlDays,
                Duration.ofSeconds(connectTimeout),
                Duration.ofSeconds(requestTimeout),
                Duration.ofSeconds(healthTimeout),
                maxRequestSize,
                soundCloudClientId,
                soundCloudClientSecret,
                mdnsEnabled
        );
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static boolean boolEnv(String name, boolean fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "1", "true", "yes", "on" -> true;
            case "0", "false", "no", "off" -> false;
            default -> throw new IllegalArgumentException(name + " must be true or false.");
        };
    }

    private static int intEnv(String name, int fallback, int min, int max) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            if (parsed < min || parsed > max) {
                throw new IllegalArgumentException(name + " must be between " + min + " and " + max + ".");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer.", e);
        }
    }
}
