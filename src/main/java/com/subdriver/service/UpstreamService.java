package com.subdriver.service;

import com.subdriver.config.AppConfig;
import com.subdriver.model.HealthStatus;
import com.subdriver.model.UpstreamInstance;
import com.subdriver.repository.UpstreamInstanceRepository;
import com.subdriver.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * Upstream instance management, URL normalization, health checks, and startup seeding.
 */
public final class UpstreamService {
    private static final Logger log = LoggerFactory.getLogger(UpstreamService.class);
    private static final Pattern HOST_PATTERN = Pattern.compile("[a-z0-9.-]+(?::\\d{1,5})?");
    private static final int MAX_NAME_LENGTH = 80;
    private static final int MAX_ERROR_LENGTH = 300;

    private final UpstreamInstanceRepository repository;
    private final HttpClient httpClient;
    private final Duration healthTimeout;

    public UpstreamService(UpstreamInstanceRepository repository, HttpClient httpClient, Duration healthTimeout) {
        this.repository = repository;
        this.httpClient = httpClient;
        this.healthTimeout = healthTimeout;
    }

    public List<UpstreamInstance> list() {
        return repository.findAll();
    }

    /** Seeds the table from SUBDRIVER_UPSTREAM_URLS only when the table is empty. */
    public void seedFromConfig(List<String> upstreamUrls) {
        if (upstreamUrls == null || upstreamUrls.isEmpty() || !repository.findAll().isEmpty()) {
            return;
        }
        int index = 1;
        for (String rawUrl : upstreamUrls) {
            String baseUrl = normalizeBaseUrl(rawUrl);
            if (repository.existsByBaseUrl(baseUrl, null)) {
                continue;
            }
            String name = "Instance " + index;
            repository.insert(name, baseUrl, index * 10, true);
            log.info("Seeded upstream instance '{}' at {}.", name, baseUrl);
            index++;
        }
    }

    public UpstreamInstance create(InstanceInput input) {
        String name = validateName(input.name(), null);
        String baseUrl = normalizeBaseUrl(input.baseUrl());
        int priority = validatePriority(input.priority(), 100);
        boolean enabled = input.enabled() == null || input.enabled();
        if (repository.existsByBaseUrl(baseUrl, null)) {
            throw new ApiException(409, "INSTANCE_URL_TAKEN", "An upstream instance with this base URL already exists.");
        }
        return repository.insert(name, baseUrl, priority, enabled);
    }

    public UpstreamInstance update(long id, InstanceInput input) {
        UpstreamInstance current = repository.findById(id)
                .orElseThrow(() -> new ApiException(404, "INSTANCE_NOT_FOUND", "Upstream instance not found."));
        String name = validateName(input.name(), current.name());
        String baseUrl = input.baseUrl() == null ? current.baseUrl() : normalizeBaseUrl(input.baseUrl());
        int priority = validatePriority(input.priority(), current.priority());
        boolean enabled = input.enabled() == null ? current.enabled() : input.enabled();

        if (!baseUrl.equalsIgnoreCase(current.baseUrl()) && repository.existsByBaseUrl(baseUrl, id)) {
            throw new ApiException(409, "INSTANCE_URL_TAKEN", "An upstream instance with this base URL already exists.");
        }
        UpstreamInstance updated = repository.update(id, name, baseUrl, priority, enabled)
                .orElseThrow(() -> new ApiException(404, "INSTANCE_NOT_FOUND", "Upstream instance not found."));
        if (!baseUrl.equalsIgnoreCase(current.baseUrl())) {
            repository.resetHealth(id, Instant.now().toString());
            return repository.findById(id).orElse(updated);
        }
        return updated;
    }

    public void delete(long id) {
        if (!repository.delete(id)) {
            throw new ApiException(404, "INSTANCE_NOT_FOUND", "Upstream instance not found.");
        }
    }

    /** Calls {@code GET /healthcheck} on one instance and stores the result. */
    public UpstreamInstance check(long id) {
        UpstreamInstance instance = repository.findById(id)
                .orElseThrow(() -> new ApiException(404, "INSTANCE_NOT_FOUND", "Upstream instance not found."));

        long started = System.nanoTime();
        HealthStatus status;
        String error = null;
        Long latencyMs = null;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(instance.baseUrl() + "/healthcheck"))
                    .timeout(healthTimeout)
                    .header("Accept", "application/json, text/plain, */*")
                    .header("User-Agent", AppConfig.NAME + "/" + AppConfig.VERSION)
                    .GET()
                    .build();
            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            latencyMs = elapsedMillis(started);
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                String body = new String(response.body(), StandardCharsets.UTF_8).trim();
                if ("OK".equals(body)) {
                    status = HealthStatus.UP;
                } else {
                    status = HealthStatus.DOWN;
                    error = "Health check returned HTTP " + response.statusCode()
                            + " but not the Piped OK reply. Use the Piped API URL, not the frontend URL.";
                }
            } else {
                status = HealthStatus.DOWN;
                error = "Health check returned HTTP " + response.statusCode() + ".";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            status = HealthStatus.DOWN;
            error = "Health check was interrupted.";
        } catch (Exception e) {
            latencyMs = elapsedMillis(started);
            status = HealthStatus.DOWN;
            error = truncate(e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        }

        final Long latency = latencyMs;
        final String finalError = error;
        final HealthStatus finalStatus = status;
        return repository.updateHealth(id, finalStatus, latency, finalError, Instant.now().toString())
                .orElseThrow(() -> new ApiException(404, "INSTANCE_NOT_FOUND", "Upstream instance not found."));
    }

    /** Checks every instance in parallel on virtual threads. */
    public List<UpstreamInstance> checkAll() {
        List<UpstreamInstance> instances = repository.findAll();
        if (instances.isEmpty()) {
            return List.of();
        }
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<UpstreamInstance>> futures = new ArrayList<>();
            for (UpstreamInstance instance : instances) {
                futures.add(CompletableFuture.supplyAsync(() -> check(instance.id()), executor));
            }
            List<UpstreamInstance> results = new ArrayList<>();
            for (CompletableFuture<UpstreamInstance> future : futures) {
                results.add(future.join());
            }
            return results;
        }
    }

    public static String normalizeBaseUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ApiException(400, "INVALID_UPSTREAM_URL", "baseUrl is required.");
        }
        String candidate = rawUrl.trim();
        if (!candidate.contains("://")) {
            candidate = "https://" + candidate;
        }
        final URI uri;
        try {
            uri = URI.create(candidate);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "INVALID_UPSTREAM_URL", "baseUrl is not a valid URL.");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new ApiException(400, "INVALID_UPSTREAM_URL", "baseUrl must use http or https.");
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new ApiException(400, "INVALID_UPSTREAM_URL",
                    "baseUrl must contain only a scheme, host, optional port, and optional path.");
        }
        String authority = uri.getRawAuthority();
        if (authority == null || !HOST_PATTERN.matcher(authority.toLowerCase(Locale.ROOT)).matches()) {
            throw new ApiException(400, "INVALID_UPSTREAM_URL", "baseUrl has an invalid host.");
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        path = path.replaceAll("/+$", "");
        return scheme + "://" + authority.toLowerCase(Locale.ROOT) + path;
    }

    private static String validateName(String requestedName, String fallback) {
        String name = requestedName == null ? fallback : requestedName.trim();
        if (name == null || name.isEmpty()) {
            throw new ApiException(400, "INVALID_INSTANCE_NAME", "name is required.");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            throw new ApiException(400, "INVALID_INSTANCE_NAME",
                    "Instance name must be at most " + MAX_NAME_LENGTH + " characters.");
        }
        return name;
    }

    private static int validatePriority(Integer requestedPriority, int fallback) {
        int priority = requestedPriority == null ? fallback : requestedPriority;
        if (priority < 0 || priority > 10_000) {
            throw new ApiException(400, "INVALID_PRIORITY", "priority must be between 0 and 10000.");
        }
        return priority;
    }

    private static long elapsedMillis(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private static String truncate(String value) {
        if (value == null) {
            return "Health check failed.";
        }
        return value.length() <= MAX_ERROR_LENGTH ? value : value.substring(0, MAX_ERROR_LENGTH);
    }

    /** Partial update input; null fields keep their current value. */
    public record InstanceInput(String name, String baseUrl, Integer priority, Boolean enabled) {
    }
}
