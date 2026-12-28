package com.subdriver.security;

import com.subdriver.model.Account;
import com.subdriver.model.AccountRole;
import com.subdriver.model.Profile;
import com.subdriver.repository.AccountRepository;
import com.subdriver.repository.ProfileRepository;
import com.subdriver.repository.TokenRepository;
import com.subdriver.web.ApiException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Local account registration, login, PIN checks, and bearer-token handling.
 */
public final class AuthService {
    private static final Pattern USERNAME_PATTERN = Pattern.compile("[A-Za-z0-9._-]{3,32}");
    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int MAX_PASSWORD_LENGTH = 200;
    private static final int MAX_TOKEN_LABEL_LENGTH = 80;

    private final AccountRepository accounts;
    private final ProfileRepository profiles;
    private final TokenRepository tokens;
    private final PasswordHasher hasher;
    private final Duration tokenTtl;
    private final SecureRandom secureRandom = new SecureRandom();

    public AuthService(AccountRepository accounts, ProfileRepository profiles, TokenRepository tokens,
                       PasswordHasher hasher, Duration tokenTtl) {
        this.accounts = accounts;
        this.profiles = profiles;
        this.tokens = tokens;
        this.hasher = hasher;
        this.tokenTtl = tokenTtl;
    }

    public boolean setupRequired() {
        return accounts.count() == 0;
    }

    public List<Account> listAccounts() {
        return accounts.findAll();
    }

    /**
     * Creates an account. The first account is always an ADMIN and needs no actor.
     * Later accounts need an account-scoped ADMIN token.
     */
    public Account register(String username, String password, AccountRole requestedRole, AuthPrincipal actor) {
        boolean first = setupRequired();
        if (!first) {
            if (actor == null || !isAdminAccount(actor)) {
                throw new ApiException(403, "ADMIN_REQUIRED", "Only an admin account can create accounts.");
            }
        }

        String cleanUsername = username == null ? "" : username.trim();
        if (!USERNAME_PATTERN.matcher(cleanUsername).matches()) {
            throw new ApiException(400, "INVALID_USERNAME",
                    "Username must be 3 to 32 characters using letters, digits, dot, underscore, or hyphen.");
        }
        if (password == null || password.length() < MIN_PASSWORD_LENGTH || password.length() > MAX_PASSWORD_LENGTH) {
            throw new ApiException(400, "INVALID_PASSWORD",
                    "Password must be " + MIN_PASSWORD_LENGTH + " to " + MAX_PASSWORD_LENGTH + " characters.");
        }
        if (accounts.usernameExists(cleanUsername)) {
            throw new ApiException(409, "USERNAME_TAKEN", "That username is already in use.");
        }

        AccountRole role = first ? AccountRole.ADMIN : (requestedRole == null ? AccountRole.MEMBER : requestedRole);
        return accounts.insert(cleanUsername, hasher.hash(password), role);
    }

    /** Logs in with a username and password, optionally unlocking one profile with its PIN. */
    public LoginResult login(String username, String password, Long profileId, String pin, String label) {
        String cleanUsername = username == null ? "" : username.trim();
        AccountRepository.Credentials credentials = accounts.findCredentialsByUsername(cleanUsername).orElse(null);
        if (credentials == null || password == null || !hasher.verify(password, credentials.passwordHash())) {
            throw new ApiException(401, "INVALID_CREDENTIALS", "Username or password is not correct.");
        }

        Profile profile = null;
        if (profileId != null) {
            profile = profiles.findById(profileId)
                    .filter(candidate -> candidate.accountId() == credentials.account().id())
                    .orElseThrow(() -> new ApiException(404, "PROFILE_NOT_FOUND", "Profile not found."));
            if (profile.pinProtected()) {
                if (pin == null || pin.isBlank()) {
                    throw new ApiException(401, "PIN_REQUIRED", "This profile requires a PIN.");
                }
                String pinHash = profiles.findPinHash(profile.id()).orElse("");
                if (!hasher.verify(pin.trim(), pinHash)) {
                    throw new ApiException(401, "INVALID_PIN", "The profile PIN is not correct.");
                }
            }
        }

        return issueToken(credentials.account(), profile, label);
    }

    private LoginResult issueToken(Account account, Profile profile, String label) {
        Instant now = Instant.now();
        tokens.deleteExpired(now.toString());
        byte[] random = new byte[32];
        secureRandom.nextBytes(random);
        String rawToken = "sdr_" + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String expiresAt = now.plus(tokenTtl).toString();
        String cleanLabel = label == null || label.isBlank() ? null : label.trim();
        if (cleanLabel != null && cleanLabel.length() > MAX_TOKEN_LABEL_LENGTH) {
            throw new ApiException(400, "INVALID_LABEL",
                    "Token label must be at most " + MAX_TOKEN_LABEL_LENGTH + " characters.");
        }
        tokens.insert(sha256Hex(rawToken), account.id(), profile == null ? null : profile.id(),
                cleanLabel, now.toString(), expiresAt);
        return new LoginResult(rawToken, "Bearer", expiresAt, account, profile);
    }

    public AuthPrincipal authenticate(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            throw new ApiException(401, "UNAUTHORIZED", "A bearer token is required.");
        }
        String header = authorizationHeader.trim();
        if (header.length() < 8 || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new ApiException(401, "UNAUTHORIZED", "The Authorization header must use Bearer authentication.");
        }
        String rawToken = header.substring(7).trim();
        if (rawToken.isEmpty()) {
            throw new ApiException(401, "UNAUTHORIZED", "A bearer token is required.");
        }

        TokenRepository.TokenRecord token = tokens.findByHash(sha256Hex(rawToken))
                .orElseThrow(() -> new ApiException(401, "UNAUTHORIZED", "The bearer token is not valid."));
        Instant now = Instant.now();
        Instant expiresAt;
        try {
            expiresAt = Instant.parse(token.expiresAt());
        } catch (DateTimeParseException e) {
            tokens.deleteById(token.id());
            throw new ApiException(401, "TOKEN_EXPIRED", "The bearer token has expired.");
        }
        if (!expiresAt.isAfter(now)) {
            tokens.deleteById(token.id());
            throw new ApiException(401, "TOKEN_EXPIRED", "The bearer token has expired.");
        }

        Account account = accounts.findById(token.accountId())
                .orElseThrow(() -> new ApiException(401, "UNAUTHORIZED", "The token owner no longer exists."));
        Profile profile = null;
        if (token.profileId() != null) {
            profile = profiles.findById(token.profileId())
                    .filter(candidate -> candidate.accountId() == account.id())
                    .orElseThrow(() -> new ApiException(401, "UNAUTHORIZED", "The token profile no longer exists."));
        }
        tokens.touch(token.id(), now.toString());
        return new AuthPrincipal(token.id(), account, profile, token.expiresAt());
    }

    public void logout(AuthPrincipal principal) {
        tokens.deleteById(principal.tokenId());
    }

    /** True only for an account-scoped token whose account has the ADMIN role. */
    public boolean isAdminAccount(AuthPrincipal principal) {
        return principal != null && principal.profile() == null && principal.account().role() == AccountRole.ADMIN;
    }

    public static AccountRole parseRole(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return AccountRole.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "INVALID_ROLE", "Role must be ADMIN or MEMBER.");
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available in this JVM.", e);
        }
    }

    public record LoginResult(String token, String tokenType, String expiresAt, Account account, Profile profile) {
    }
}
