package com.subdriver.repository;

import com.subdriver.db.Database;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Optional;

public final class TokenRepository {
    private final Database db;

    public TokenRepository(Database db) {
        this.db = db;
    }

    public long insert(String tokenHash, long accountId, Long profileId, String label,
                       String createdAt, String expiresAt) {
        return db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO auth_tokens (token_hash, account_id, profile_id, label, created_at, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                statement.setString(1, tokenHash);
                statement.setLong(2, accountId);
                if (profileId == null) {
                    statement.setNull(3, Types.INTEGER);
                } else {
                    statement.setLong(3, profileId);
                }
                if (label == null) {
                    statement.setNull(4, Types.VARCHAR);
                } else {
                    statement.setString(4, label);
                }
                statement.setString(5, createdAt);
                statement.setString(6, expiresAt);
                statement.executeUpdate();
                try (ResultSet keys = statement.getGeneratedKeys()) {
                    keys.next();
                    return keys.getLong(1);
                }
            }
        });
    }

    public Optional<TokenRecord> findByHash(String tokenHash) {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT id, account_id, profile_id, label, created_at, expires_at, last_used_at FROM auth_tokens WHERE token_hash = ?")) {
                statement.setString(1, tokenHash);
                try (ResultSet rs = statement.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    long profileIdValue = rs.getLong("profile_id");
                    Long profileId = rs.wasNull() ? null : profileIdValue;
                    return Optional.of(new TokenRecord(
                            rs.getLong("id"),
                            rs.getLong("account_id"),
                            profileId,
                            rs.getString("label"),
                            rs.getString("created_at"),
                            rs.getString("expires_at"),
                            rs.getString("last_used_at")
                    ));
                }
            }
        });
    }

    public void touch(long tokenId, String now) {
        db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE auth_tokens SET last_used_at = ? WHERE id = ?")) {
                statement.setString(1, now);
                statement.setLong(2, tokenId);
                statement.executeUpdate();
            }
            return null;
        });
    }

    public void deleteById(long tokenId) {
        db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("DELETE FROM auth_tokens WHERE id = ?")) {
                statement.setLong(1, tokenId);
                statement.executeUpdate();
            }
            return null;
        });
    }

    public void deleteExpired(String now) {
        db.withTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM auth_tokens WHERE expires_at <= ?")) {
                statement.setString(1, now);
                statement.executeUpdate();
            }
            return null;
        });
    }

    public record TokenRecord(long id, long accountId, Long profileId, String label,
                              String createdAt, String expiresAt, String lastUsedAt) {
    }
}
