package com.subdriver.repository;

import com.subdriver.db.Database;
import com.subdriver.model.WatchProgress;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class ProgressRepository {
    private final Database db;

    public ProgressRepository(Database db) {
        this.db = db;
    }

    public WatchProgress upsert(long profileId, String videoId, long positionSeconds,
                                long durationSeconds, boolean completed) {
        return db.withTransaction(connection -> {
            String now = Instant.now().toString();
            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO watch_progress
                        (profile_id, video_id, position_seconds, duration_seconds, completed, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT(profile_id, video_id) DO UPDATE SET
                        position_seconds = excluded.position_seconds,
                        duration_seconds = excluded.duration_seconds,
                        completed = excluded.completed,
                        updated_at = excluded.updated_at
                    """)) {
                statement.setLong(1, profileId);
                statement.setString(2, videoId);
                statement.setLong(3, positionSeconds);
                statement.setLong(4, durationSeconds);
                statement.setInt(5, completed ? 1 : 0);
                statement.setString(6, now);
                statement.executeUpdate();
            }
            return new WatchProgress(videoId, positionSeconds, durationSeconds, completed, now);
        });
    }

    public Optional<WatchProgress> find(long profileId, String videoId) {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT video_id, position_seconds, duration_seconds, completed, updated_at FROM watch_progress WHERE profile_id = ? AND video_id = ?")) {
                statement.setLong(1, profileId);
                statement.setString(2, videoId);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? Optional.of(mapProgress(rs)) : Optional.empty();
                }
            }
        });
    }

    public List<WatchProgress> list(long profileId, int limit) {
        return db.withConnection(connection -> {
            List<WatchProgress> items = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT video_id, position_seconds, duration_seconds, completed, updated_at FROM watch_progress WHERE profile_id = ? ORDER BY updated_at DESC, video_id LIMIT ?")) {
                statement.setLong(1, profileId);
                statement.setInt(2, limit);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        items.add(mapProgress(rs));
                    }
                }
            }
            return items;
        });
    }

    public boolean delete(long profileId, String videoId) {
        return db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM watch_progress WHERE profile_id = ? AND video_id = ?")) {
                statement.setLong(1, profileId);
                statement.setString(2, videoId);
                return statement.executeUpdate() > 0;
            }
        });
    }

    /** IDs that count as watched: explicitly completed, or at least 90% through a known duration. */
    public Set<String> findWatchedVideoIds(long profileId) {
        return db.withConnection(connection -> {
            Set<String> ids = new HashSet<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    SELECT video_id FROM watch_progress
                    WHERE profile_id = ?
                      AND (completed = 1 OR (duration_seconds > 0 AND position_seconds * 10 >= duration_seconds * 9))
                    """)) {
                statement.setLong(1, profileId);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getString(1));
                    }
                }
            }
            return ids;
        });
    }

    private static WatchProgress mapProgress(ResultSet rs) throws SQLException {
        return new WatchProgress(
                rs.getString("video_id"),
                rs.getLong("position_seconds"),
                rs.getLong("duration_seconds"),
                rs.getBoolean("completed"),
                rs.getString("updated_at")
        );
    }
}
