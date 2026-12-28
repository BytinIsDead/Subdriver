package com.subdriver.repository;

import com.subdriver.db.Database;
import com.subdriver.model.Account;
import com.subdriver.model.AccountRole;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class AccountRepository {
    private final Database db;

    public AccountRepository(Database db) {
        this.db = db;
    }

    public long count() {
        return db.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM accounts")) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    public Optional<Account> findById(long id) {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT id, username, role, created_at, updated_at FROM accounts WHERE id = ?")) {
                statement.setLong(1, id);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? Optional.of(mapAccount(rs)) : Optional.empty();
                }
            }
        });
    }

    public Optional<Credentials> findCredentialsByUsername(String username) {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT id, username, role, password_hash, created_at, updated_at FROM accounts WHERE username = ?")) {
                statement.setString(1, username);
                try (ResultSet rs = statement.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(new Credentials(mapAccount(rs), rs.getString("password_hash")));
                }
            }
        });
    }

    public List<Account> findAll() {
        return db.withConnection(connection -> {
            List<Account> accounts = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT id, username, role, created_at, updated_at FROM accounts ORDER BY username COLLATE NOCASE");
                 ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    accounts.add(mapAccount(rs));
                }
            }
            return accounts;
        });
    }

    public boolean usernameExists(String username) {
        return db.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT 1 FROM accounts WHERE username = ?")) {
                statement.setString(1, username);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }

    public Account insert(String username, String passwordHash, AccountRole role) {
        return db.withTransaction(connection -> {
            String now = Instant.now().toString();
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO accounts (username, password_hash, role, created_at, updated_at) VALUES (?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                statement.setString(1, username);
                statement.setString(2, passwordHash);
                statement.setString(3, role.name());
                statement.setString(4, now);
                statement.setString(5, now);
                statement.executeUpdate();
                try (ResultSet keys = statement.getGeneratedKeys()) {
                    keys.next();
                    return new Account(keys.getLong(1), username, role, now, now);
                }
            }
        });
    }

    private static Account mapAccount(ResultSet rs) throws SQLException {
        return new Account(
                rs.getLong("id"),
                rs.getString("username"),
                AccountRole.valueOf(rs.getString("role")),
                rs.getString("created_at"),
                rs.getString("updated_at")
        );
    }

    public record Credentials(Account account, String passwordHash) {
    }
}
