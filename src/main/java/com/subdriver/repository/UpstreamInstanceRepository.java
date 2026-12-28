package com.subdriver.repository;

import com.subdriver.db.Database;
import com.subdriver.model.HealthStatus;
import com.subdriver.model.UpstreamInstance;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class UpstreamInstanceRepository {
    private static final String SELECT = """
            SELECT id, name, base_url, priority, enabled, health_status, last_checked_at,
                   last_latency_ms, last_error, created_at, updated_at
            FROM upstream_instances
            """;

    private final Database db;

    public UpstreamInstanceRepository(Database db) {
        this.db = db;
    }

    public List<UpstreamInstance> findAll() {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    SELECT + " ORDER BY priority ASC, id ASC")) {
                return readAll(statement);
            }
        });
    }

    public List<UpstreamInstance> findEnabled() {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    SELECT + " WHERE enabled = 1 ORDER BY priority ASC, id ASC")) {
                return readAll(statement);
            }
        });
    }

    public Optional<UpstreamInstance> findById(long id) {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT + " WHERE id = ?")) {
                statement.setLong(1, id);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? Optional.of(mapInstance(rs)) : Optional.empty();
                }
            }
        });
    }

    public boolean existsByBaseUrl(String baseUrl, Long excludeId) {
        return db.withConnection(connection -> {
            String sql = excludeId == null
                    ? "SELECT 1 FROM upstream_instances WHERE base_url = ?"
                    : "SELECT 1 FROM upstream_instances WHERE base_url = ? AND id <> ?";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, baseUrl);
                if (excludeId != null) {
                    statement.setLong(2, excludeId);
                }
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }

    public UpstreamInstance insert(String name, String baseUrl, int priority, boolean enabled) {
        return db.withTransaction(connection -> {
            String now = Instant.now().toString();
            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO upstream_instances
                        (name, base_url, priority, enabled, health_status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, 'UNKNOWN', ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                statement.setString(1, name);
                statement.setString(2, baseUrl);
                statement.setInt(3, priority);
                statement.setInt(4, enabled ? 1 : 0);
                statement.setString(5, now);
                statement.setString(6, now);
                statement.executeUpdate();
                try (ResultSet keys = statement.getGeneratedKeys()) {
                    keys.next();
                    return findById(connection, keys.getLong(1)).orElseThrow();
                }
            }
        });
    }

    public Optional<UpstreamInstance> update(long id, String name, String baseUrl, int priority, boolean enabled) {
        return db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE upstream_instances SET name = ?, base_url = ?, priority = ?, enabled = ?, updated_at = ? WHERE id = ?")) {
                statement.setString(1, name);
                statement.setString(2, baseUrl);
                statement.setInt(3, priority);
                statement.setInt(4, enabled ? 1 : 0);
                statement.setString(5, Instant.now().toString());
                statement.setLong(6, id);
                if (statement.executeUpdate() == 0) {
                    return Optional.empty();
                }
            }
            return findById(connection, id);
        });
    }

    public void resetHealth(long id, String now) {
        db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    UPDATE upstream_instances
                    SET health_status = 'UNKNOWN', last_checked_at = NULL, last_latency_ms = NULL,
                        last_error = NULL, updated_at = ?
                    WHERE id = ?
                    """)) {
                statement.setString(1, now);
                statement.setLong(2, id);
                statement.executeUpdate();
            }
            return null;
        });
    }

    public Optional<UpstreamInstance> updateHealth(long id, HealthStatus status, Long latencyMs,
                                                   String error, String checkedAt) {
        return db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    UPDATE upstream_instances
                    SET health_status = ?, last_checked_at = ?, last_latency_ms = ?, last_error = ?, updated_at = ?
                    WHERE id = ?
                    """)) {
                statement.setString(1, status.name());
                statement.setString(2, checkedAt);
                if (latencyMs == null) {
                    statement.setNull(3, Types.INTEGER);
                } else {
                    statement.setLong(3, latencyMs);
                }
                if (error == null) {
                    statement.setNull(4, Types.VARCHAR);
                } else {
                    statement.setString(4, error);
                }
                statement.setString(5, Instant.now().toString());
                statement.setLong(6, id);
                if (statement.executeUpdate() == 0) {
                    return Optional.empty();
                }
            }
            return findById(connection, id);
        });
    }

    public boolean delete(long id) {
        return db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM upstream_instances WHERE id = ?")) {
                statement.setLong(1, id);
                return statement.executeUpdate() > 0;
            }
        });
    }

    private Optional<UpstreamInstance> findById(java.sql.Connection connection, long id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT + " WHERE id = ?")) {
            statement.setLong(1, id);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(mapInstance(rs)) : Optional.empty();
            }
        }
    }

    private static List<UpstreamInstance> readAll(PreparedStatement statement) throws SQLException {
        List<UpstreamInstance> instances = new ArrayList<>();
        try (ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                instances.add(mapInstance(rs));
            }
        }
        return instances;
    }

    private static UpstreamInstance mapInstance(ResultSet rs) throws SQLException {
        long latency = rs.getLong("last_latency_ms");
        Long latencyMs = rs.wasNull() ? null : latency;
        return new UpstreamInstance(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("base_url"),
                rs.getInt("priority"),
                rs.getBoolean("enabled"),
                HealthStatus.valueOf(rs.getString("health_status")),
                rs.getString("last_checked_at"),
                latencyMs,
                rs.getString("last_error"),
                rs.getString("created_at"),
                rs.getString("updated_at")
        );
    }
}
