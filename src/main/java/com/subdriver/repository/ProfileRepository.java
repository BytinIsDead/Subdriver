package com.subdriver.repository;

import com.subdriver.db.Database;
import com.subdriver.model.AgeTier;
import com.subdriver.model.Profile;
import com.subdriver.model.ProfileRule;
import com.subdriver.model.ProfileType;
import com.subdriver.model.QolSettings;
import com.subdriver.model.RuleType;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class ProfileRepository {
    private static final String PROFILE_SELECT = """
            SELECT p.id, p.account_id, p.name, p.profile_type, p.age_tier,
                   p.pin_hash IS NOT NULL AS pin_protected,
                   EXISTS (SELECT 1 FROM upstream_tokens ut WHERE ut.profile_id = p.id) AS has_upstream_token,
                   p.hide_shorts, p.hide_livestreams, p.hide_watched,
                   p.created_at, p.updated_at
            FROM profiles p
            """;

    private final Database db;

    public ProfileRepository(Database db) {
        this.db = db;
    }

    public long count() {
        return db.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM profiles")) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    public Optional<Profile> findById(long id) {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(PROFILE_SELECT + " WHERE p.id = ?")) {
                statement.setLong(1, id);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? Optional.of(mapProfile(rs)) : Optional.empty();
                }
            }
        });
    }

    public List<Profile> findByAccountId(long accountId) {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    PROFILE_SELECT + " WHERE p.account_id = ? ORDER BY p.name COLLATE NOCASE, p.id")) {
                statement.setLong(1, accountId);
                return readProfiles(statement);
            }
        });
    }

    public List<Profile> findAll() {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    PROFILE_SELECT + " ORDER BY p.account_id, p.name COLLATE NOCASE, p.id")) {
                return readProfiles(statement);
            }
        });
    }

    private static List<Profile> readProfiles(PreparedStatement statement) throws SQLException {
        List<Profile> profiles = new ArrayList<>();
        try (ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                profiles.add(mapProfile(rs));
            }
        }
        return profiles;
    }

    public boolean nameExists(long accountId, String name, long excludeProfileId) {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT 1 FROM profiles WHERE account_id = ? AND name = ? AND id <> ?")) {
                statement.setLong(1, accountId);
                statement.setString(2, name);
                statement.setLong(3, excludeProfileId);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }

    public Profile insert(long accountId, String name, ProfileType type, AgeTier ageTier, QolSettings qol) {
        return db.withTransaction(connection -> {
            String now = Instant.now().toString();
            long id;
            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO profiles
                        (account_id, name, profile_type, age_tier, hide_shorts, hide_livestreams, hide_watched, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                statement.setLong(1, accountId);
                statement.setString(2, name);
                statement.setString(3, type.name());
                statement.setString(4, ageTier.name());
                statement.setInt(5, qol.hideShorts() ? 1 : 0);
                statement.setInt(6, qol.hideLivestreams() ? 1 : 0);
                statement.setInt(7, qol.hideWatched() ? 1 : 0);
                statement.setString(8, now);
                statement.setString(9, now);
                statement.executeUpdate();
                try (ResultSet keys = statement.getGeneratedKeys()) {
                    keys.next();
                    id = keys.getLong(1);
                }
            }
            return findById(connection, id).orElseThrow();
        });
    }

    private Optional<Profile> findById(java.sql.Connection connection, long id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(PROFILE_SELECT + " WHERE p.id = ?")) {
            statement.setLong(1, id);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(mapProfile(rs)) : Optional.empty();
            }
        }
    }

    public void updateBasics(long id, String name, ProfileType type, AgeTier ageTier) {
        db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE profiles SET name = ?, profile_type = ?, age_tier = ?, updated_at = ? WHERE id = ?")) {
                statement.setString(1, name);
                statement.setString(2, type.name());
                statement.setString(3, ageTier.name());
                statement.setString(4, Instant.now().toString());
                statement.setLong(5, id);
                statement.executeUpdate();
            }
            return null;
        });
    }

    public void updateQol(long id, QolSettings qol) {
        db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE profiles SET hide_shorts = ?, hide_livestreams = ?, hide_watched = ?, updated_at = ? WHERE id = ?")) {
                statement.setInt(1, qol.hideShorts() ? 1 : 0);
                statement.setInt(2, qol.hideLivestreams() ? 1 : 0);
                statement.setInt(3, qol.hideWatched() ? 1 : 0);
                statement.setString(4, Instant.now().toString());
                statement.setLong(5, id);
                statement.executeUpdate();
            }
            return null;
        });
    }

    public Optional<String> findPinHash(long profileId) {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT pin_hash FROM profiles WHERE id = ?")) {
                statement.setLong(1, profileId);
                try (ResultSet rs = statement.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.ofNullable(rs.getString(1));
                }
            }
        });
    }

    public void updatePinHash(long profileId, String pinHashOrNull) {
        db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE profiles SET pin_hash = ?, updated_at = ? WHERE id = ?")) {
                if (pinHashOrNull == null) {
                    statement.setNull(1, Types.VARCHAR);
                } else {
                    statement.setString(1, pinHashOrNull);
                }
                statement.setString(2, Instant.now().toString());
                statement.setLong(3, profileId);
                statement.executeUpdate();
            }
            return null;
        });
    }

    public Optional<String> findUpstreamToken(long profileId) {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT token FROM upstream_tokens WHERE profile_id = ?")) {
                statement.setLong(1, profileId);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
                }
            }
        });
    }

    public void updateUpstreamToken(long profileId, String tokenOrNull) {
        db.withTransaction(connection -> {
            String now = Instant.now().toString();
            if (tokenOrNull == null) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM upstream_tokens WHERE profile_id = ?")) {
                    statement.setLong(1, profileId);
                    statement.executeUpdate();
                }
            } else {
                try (PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO upstream_tokens (profile_id, token, updated_at) VALUES (?, ?, ?)
                        ON CONFLICT(profile_id) DO UPDATE SET token = excluded.token, updated_at = excluded.updated_at
                        """)) {
                    statement.setLong(1, profileId);
                    statement.setString(2, tokenOrNull);
                    statement.setString(3, now);
                    statement.executeUpdate();
                }
            }
            touchProfile(connection, profileId, now);
            return null;
        });
    }

    public List<ProfileRule> findRules(long profileId) {
        return db.withConnection(connection -> {
            List<ProfileRule> rules = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT profile_id, rule_type, value, normalized_value FROM profile_rules WHERE profile_id = ? ORDER BY rule_type, normalized_value")) {
                statement.setLong(1, profileId);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        rules.add(new ProfileRule(
                                rs.getLong("profile_id"),
                                RuleType.valueOf(rs.getString("rule_type")),
                                rs.getString("value"),
                                rs.getString("normalized_value")
                        ));
                    }
                }
            }
            return rules;
        });
    }

    /** Replaces all blocklist rules for a profile in one transaction. */
    public void replaceRules(long profileId, List<ProfileRule> rules) {
        db.withTransaction(connection -> {
            String now = Instant.now().toString();
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM profile_rules WHERE profile_id = ?")) {
                delete.setLong(1, profileId);
                delete.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT OR IGNORE INTO profile_rules (profile_id, rule_type, value, normalized_value, created_at) VALUES (?, ?, ?, ?, ?)")) {
                for (ProfileRule rule : rules) {
                    insert.setLong(1, profileId);
                    insert.setString(2, rule.ruleType().name());
                    insert.setString(3, rule.value());
                    insert.setString(4, rule.normalizedValue());
                    insert.setString(5, now);
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            touchProfile(connection, profileId, now);
            return null;
        });
    }

    public boolean delete(long profileId) {
        return db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("DELETE FROM profiles WHERE id = ?")) {
                statement.setLong(1, profileId);
                return statement.executeUpdate() > 0;
            }
        });
    }

    private static void touchProfile(java.sql.Connection connection, long profileId, String now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE profiles SET updated_at = ? WHERE id = ?")) {
            statement.setString(1, now);
            statement.setLong(2, profileId);
            statement.executeUpdate();
        }
    }

    private static Profile mapProfile(ResultSet rs) throws SQLException {
        QolSettings qol = new QolSettings(
                rs.getBoolean("hide_shorts"),
                rs.getBoolean("hide_livestreams"),
                rs.getBoolean("hide_watched")
        );
        return new Profile(
                rs.getLong("id"),
                rs.getLong("account_id"),
                rs.getString("name"),
                ProfileType.valueOf(rs.getString("profile_type")),
                AgeTier.valueOf(rs.getString("age_tier")),
                rs.getBoolean("pin_protected"),
                rs.getBoolean("has_upstream_token"),
                qol,
                rs.getString("created_at"),
                rs.getString("updated_at")
        );
    }
}
