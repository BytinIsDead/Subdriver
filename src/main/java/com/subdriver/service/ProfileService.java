package com.subdriver.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.subdriver.model.Account;
import com.subdriver.model.AccountRole;
import com.subdriver.model.AgeTier;
import com.subdriver.model.Profile;
import com.subdriver.model.ProfileRule;
import com.subdriver.model.ProfileType;
import com.subdriver.model.QolSettings;
import com.subdriver.model.RuleType;
import com.subdriver.repository.AccountRepository;
import com.subdriver.repository.ProfileRepository;
import com.subdriver.security.AuthPrincipal;
import com.subdriver.security.PasswordHasher;
import com.subdriver.web.ApiException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Profile management rules, validation, visibility, and policy assembly for the proxy.
 */
public final class ProfileService {
    private static final int MAX_NAME_LENGTH = 60;
    private static final int MAX_PIN_LENGTH = 8;
    private static final int MAX_UPSTREAM_TOKEN_LENGTH = 8192;
    private static final int MAX_KEYWORDS = 200;
    private static final int MAX_CHANNELS = 200;
    private static final int MAX_KEYWORD_LENGTH = 100;
    private static final int MAX_CHANNEL_LENGTH = 200;
    private static final Pattern PIN_PATTERN = Pattern.compile("\\d{4,8}");

    private final ProfileRepository profiles;
    private final AccountRepository accounts;
    private final PasswordHasher hasher;

    public ProfileService(ProfileRepository profiles, AccountRepository accounts, PasswordHasher hasher) {
        this.profiles = profiles;
        this.accounts = accounts;
        this.hasher = hasher;
    }

    public long count() {
        return profiles.count();
    }

    public List<ProfileView> list(AuthPrincipal principal) {
        if (isAdminAccount(principal)) {
            return profiles.findAll().stream().map(this::toView).toList();
        }
        if (principal.profile() != null) {
            Profile fresh = profiles.findById(principal.profile().id())
                    .orElseThrow(() -> new ApiException(401, "UNAUTHORIZED", "The token profile no longer exists."));
            return List.of(toView(fresh));
        }
        return profiles.findByAccountId(principal.account().id()).stream().map(this::toView).toList();
    }

    /** Admin view: every profile with its account username. */
    public List<ProfileView> listAll() {
        return profiles.findAll().stream().map(this::toView).toList();
    }

    public ProfileView get(AuthPrincipal principal, long profileId) {
        return toView(requireVisible(principal, profileId));
    }

    public ProfileView create(AuthPrincipal principal, ObjectNode body) {
        requireAccountToken(principal);

        long accountId = principal.account().id();
        if (body.has("accountId")) {
            JsonNode accountNode = body.get("accountId");
            if (!accountNode.isIntegralNumber()) {
                throw new ApiException(400, "INVALID_ACCOUNT", "accountId must be an integer.");
            }
            long requested = accountNode.asLong();
            if (requested != accountId) {
                if (!isAdminAccount(principal)) {
                    throw new ApiException(403, "ADMIN_REQUIRED", "Only an admin can create a profile for another account.");
                }
                accounts.findById(requested)
                        .orElseThrow(() -> new ApiException(404, "ACCOUNT_NOT_FOUND", "Account not found."));
                accountId = requested;
            }
        }

        String name = requiredName(body, "name");
        ProfileType type = parseProfileType(optionalTextValue(body, "profileType"), ProfileType.STANDARD);
        AgeTier tier = parseAgeTier(optionalTextValue(body, "ageTier"), AgeTier.EVERYONE);
        QolSettings qol = parseQol(body, QolSettings.DEFAULTS);
        String pinHash = null;
        if (body.has("pin") && !body.get("pin").isNull()) {
            String pin = validatePin(body.get("pin"));
            if (pin != null) {
                pinHash = hasher.hash(pin);
            }
        }
        String upstreamToken = null;
        if (body.has("upstreamToken") && !body.get("upstreamToken").isNull()) {
            upstreamToken = validateUpstreamToken(body.get("upstreamToken"));
        }
        boolean rulesProvided = body.has("blockedKeywords") || body.has("blockedChannels");
        List<ProfileRule> newRules = rulesProvided
                ? buildRules(null, body)
                : List.of();

        if (profiles.nameExists(accountId, name, -1L)) {
            throw new ApiException(409, "PROFILE_NAME_TAKEN", "That account already has a profile with this name.");
        }

        Profile created = profiles.insert(accountId, name, type, tier, qol);
        if (pinHash != null) {
            profiles.updatePinHash(created.id(), pinHash);
        }
        if (upstreamToken != null) {
            profiles.updateUpstreamToken(created.id(), upstreamToken);
        }
        if (rulesProvided) {
            profiles.replaceRules(created.id(), newRules);
        }
        return toView(profiles.findById(created.id()).orElseThrow());
    }

    public ProfileView update(AuthPrincipal principal, long profileId, ObjectNode body) {
        requireAccountToken(principal);
        Profile current = requireManageable(principal, profileId);

        boolean basicsChanged = false;
        String name = current.name();
        ProfileType type = current.profileType();
        AgeTier tier = current.ageTier();

        if (body.has("name")) {
            name = requiredName(body, "name");
            basicsChanged = true;
        }
        if (body.has("profileType")) {
            type = parseProfileType(requiredText(body, "profileType"), type);
            basicsChanged = true;
        }
        if (body.has("ageTier")) {
            tier = parseAgeTier(requiredText(body, "ageTier"), tier);
            basicsChanged = true;
        }
        if (basicsChanged && !name.equals(current.name())
                && profiles.nameExists(current.accountId(), name, profileId)) {
            throw new ApiException(409, "PROFILE_NAME_TAKEN", "That account already has a profile with this name.");
        }

        boolean qolProvided = body.has("qol");
        QolSettings qol = qolProvided ? parseQol(body, current.qol()) : current.qol();

        boolean pinProvided = body.has("pin");
        String pendingPinHash = null;
        if (pinProvided) {
            if (!body.get("pin").isNull()) {
                String pin = validatePin(body.get("pin"));
                pendingPinHash = pin == null ? null : hasher.hash(pin);
            }
        }

        boolean tokenProvided = body.has("upstreamToken");
        String pendingUpstreamToken = null;
        if (tokenProvided && !body.get("upstreamToken").isNull()) {
            pendingUpstreamToken = validateUpstreamToken(body.get("upstreamToken"));
        }

        boolean keywordsProvided = body.has("blockedKeywords");
        boolean channelsProvided = body.has("blockedChannels");
        boolean rulesProvided = keywordsProvided || channelsProvided;
        List<ProfileRule> newRules = rulesProvided
                ? buildRules(profileId, body)
                : List.of();

        // Every input is validated before anything is written.
        if (basicsChanged) {
            profiles.updateBasics(profileId, name, type, tier);
        }
        if (qolProvided) {
            profiles.updateQol(profileId, qol);
        }
        if (pinProvided) {
            profiles.updatePinHash(profileId, pendingPinHash);
        }
        if (tokenProvided) {
            profiles.updateUpstreamToken(profileId, pendingUpstreamToken);
        }
        if (rulesProvided) {
            profiles.replaceRules(profileId, newRules);
        }
        return toView(profiles.findById(profileId).orElseThrow());
    }

    public void delete(AuthPrincipal principal, long profileId) {
        requireAccountToken(principal);
        requireManageable(principal, profileId);
        profiles.delete(profileId);
    }

    /** Loads everything the proxy needs for one request. */
    public ProxyProfile loadForProxy(long profileId) {
        Profile profile = profiles.findById(profileId)
                .orElseThrow(() -> new ApiException(401, "UNAUTHORIZED", "The token profile no longer exists."));
        List<ProfileRule> rules = profiles.findRules(profileId);
        Set<String> keywords = new java.util.HashSet<>();
        Set<String> channels = new java.util.HashSet<>();
        for (ProfileRule rule : rules) {
            if (rule.ruleType() == RuleType.KEYWORD) {
                keywords.add(rule.normalizedValue());
            } else {
                channels.add(rule.normalizedValue());
            }
        }
        ProfilePolicy policy = new ProfilePolicy(profile.id(), profile.name(), profile.ageTier(), keywords, channels);
        String upstreamToken = profiles.findUpstreamToken(profileId).orElse(null);
        return new ProxyProfile(profile, policy, profile.qol(), upstreamToken);
    }

    private Profile requireVisible(AuthPrincipal principal, long profileId) {
        Profile profile = profiles.findById(profileId)
                .orElseThrow(() -> new ApiException(404, "PROFILE_NOT_FOUND", "Profile not found."));
        if (isAdminAccount(principal)) {
            return profile;
        }
        if (profile.accountId() != principal.account().id()) {
            throw new ApiException(404, "PROFILE_NOT_FOUND", "Profile not found.");
        }
        if (principal.profile() != null && principal.profile().id() != profileId) {
            throw new ApiException(404, "PROFILE_NOT_FOUND", "Profile not found.");
        }
        return profile;
    }

    private Profile requireManageable(AuthPrincipal principal, long profileId) {
        Profile profile = profiles.findById(profileId)
                .orElseThrow(() -> new ApiException(404, "PROFILE_NOT_FOUND", "Profile not found."));
        if (!isAdminAccount(principal) && profile.accountId() != principal.account().id()) {
            throw new ApiException(404, "PROFILE_NOT_FOUND", "Profile not found.");
        }
        return profile;
    }

    private ProfileView toView(Profile profile) {
        String accountUsername = accounts.findById(profile.accountId())
                .map(Account::username).orElse("(deleted)");
        List<String> keywords = new ArrayList<>();
        List<String> channels = new ArrayList<>();
        for (ProfileRule rule : profiles.findRules(profile.id())) {
            if (rule.ruleType() == RuleType.KEYWORD) {
                keywords.add(rule.value());
            } else {
                channels.add(rule.value());
            }
        }
        return new ProfileView(
                profile.id(),
                profile.accountId(),
                accountUsername,
                profile.name(),
                profile.profileType(),
                profile.ageTier(),
                profile.pinProtected(),
                profile.hasUpstreamToken(),
                profile.qol(),
                List.copyOf(keywords),
                List.copyOf(channels),
                profile.createdAt(),
                profile.updatedAt()
        );
    }

    private static boolean isAdminAccount(AuthPrincipal principal) {
        return principal.profile() == null && principal.account().role() == AccountRole.ADMIN;
    }

    private static void requireAccountToken(AuthPrincipal principal) {
        if (principal.profile() != null) {
            throw new ApiException(403, "ACCOUNT_TOKEN_REQUIRED",
                    "Profile tokens cannot change profiles. Sign in with the account token.");
        }
    }

    private static String requiredText(ObjectNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || !value.isTextual()) {
            throw new ApiException(400, "INVALID_FIELD", field + " is required and must be a string.");
        }
        String text = value.asText().trim();
        if (text.isEmpty()) {
            throw new ApiException(400, "INVALID_FIELD", field + " must not be empty.");
        }
        return text;
    }

    private static String optionalTextValue(ObjectNode body, String field) {
        if (!body.has(field) || body.get(field).isNull()) {
            return null;
        }
        JsonNode value = body.get(field);
        if (!value.isTextual()) {
            throw new ApiException(400, "INVALID_FIELD", field + " must be a string.");
        }
        return value.asText().trim();
    }

    private static String requiredName(ObjectNode body, String field) {
        String name = requiredText(body, field);
        if (name.length() > MAX_NAME_LENGTH) {
            throw new ApiException(400, "INVALID_FIELD", "Profile name must be at most " + MAX_NAME_LENGTH + " characters.");
        }
        return name;
    }

    private static ProfileType parseProfileType(String value, ProfileType fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return ProfileType.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "INVALID_PROFILE_TYPE", "profileType must be ADMIN, STANDARD, or KID.");
        }
    }

    private static AgeTier parseAgeTier(String value, AgeTier fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return AgeTier.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "INVALID_AGE_TIER",
                    "ageTier must be EVERYONE, TEEN_13, MATURE_16, or UNRESTRICTED_18.");
        }
    }

    private static QolSettings parseQol(ObjectNode body, QolSettings base) {
        if (!body.has("qol")) {
            return base;
        }
        JsonNode qolNode = body.get("qol");
        if (!qolNode.isObject()) {
            throw new ApiException(400, "INVALID_QOL", "qol must be an object.");
        }
        boolean hideShorts = booleanField(qolNode, "hideShorts", base.hideShorts());
        boolean hideLivestreams = booleanField(qolNode, "hideLivestreams", base.hideLivestreams());
        boolean hideWatched = booleanField(qolNode, "hideWatched", base.hideWatched());
        return new QolSettings(hideShorts, hideLivestreams, hideWatched);
    }

    private static boolean booleanField(JsonNode object, String field, boolean fallback) {
        if (!object.has(field)) {
            return fallback;
        }
        JsonNode value = object.get(field);
        if (!value.isBoolean()) {
            throw new ApiException(400, "INVALID_QOL", "qol." + field + " must be true or false.");
        }
        return value.asBoolean();
    }

    /** Returns a trimmed PIN, or null for an empty string (which clears the PIN). */
    private static String validatePin(JsonNode node) {
        if (!node.isTextual()) {
            throw new ApiException(400, "INVALID_PIN", "PIN must be a string of 4 to 8 digits.");
        }
        String pin = node.asText().trim();
        if (pin.isEmpty()) {
            return null;
        }
        if (pin.length() > MAX_PIN_LENGTH || !PIN_PATTERN.matcher(pin).matches()) {
            throw new ApiException(400, "INVALID_PIN", "PIN must be 4 to 8 digits.");
        }
        return pin;
    }

    /** Returns a trimmed token, or null for an empty string (which switches to local-only mode). */
    private static String validateUpstreamToken(JsonNode node) {
        if (!node.isTextual()) {
            throw new ApiException(400, "INVALID_UPSTREAM_TOKEN", "upstreamToken must be a string or null.");
        }
        String token = node.asText().trim();
        if (token.isEmpty()) {
            return null;
        }
        if (token.length() > MAX_UPSTREAM_TOKEN_LENGTH) {
            throw new ApiException(400, "INVALID_UPSTREAM_TOKEN",
                    "upstreamToken must be at most " + MAX_UPSTREAM_TOKEN_LENGTH + " characters.");
        }
        return token;
    }

    /**
     * Validates both blocklists and merges them with the existing rules of any list not supplied.
     */
    private List<ProfileRule> buildRules(Long profileId, ObjectNode body) {
        Map<String, String> keywords = new LinkedHashMap<>();
        Map<String, String> channels = new LinkedHashMap<>();

        if (profileId != null) {
            for (ProfileRule rule : profiles.findRules(profileId)) {
                if (rule.ruleType() == RuleType.KEYWORD) {
                    keywords.putIfAbsent(rule.normalizedValue(), rule.value());
                } else {
                    channels.putIfAbsent(rule.normalizedValue(), rule.value());
                }
            }
        }
        if (body.has("blockedKeywords")) {
            keywords.clear();
            parseRuleArray(body.get("blockedKeywords"), RuleType.KEYWORD, keywords);
        }
        if (body.has("blockedChannels")) {
            channels.clear();
            parseRuleArray(body.get("blockedChannels"), RuleType.CHANNEL, channels);
        }

        List<ProfileRule> rules = new ArrayList<>();
        // The repository binds rules to the real profile ID; this field is only a placeholder on create.
        long ownerProfileId = profileId == null ? 0L : profileId;
        keywords.forEach((normalized, value) ->
                rules.add(new ProfileRule(ownerProfileId, RuleType.KEYWORD, value, normalized)));
        channels.forEach((normalized, value) ->
                rules.add(new ProfileRule(ownerProfileId, RuleType.CHANNEL, value, normalized)));
        return rules;
    }

    private static void parseRuleArray(JsonNode node, RuleType type, Map<String, String> target) {
        if (!node.isArray()) {
            throw new ApiException(400, "INVALID_RULES", (type == RuleType.KEYWORD ? "blockedKeywords" : "blockedChannels") + " must be an array of strings.");
        }
        int maxCount = type == RuleType.KEYWORD ? MAX_KEYWORDS : MAX_CHANNELS;
        int maxLength = type == RuleType.KEYWORD ? MAX_KEYWORD_LENGTH : MAX_CHANNEL_LENGTH;
        if (node.size() > maxCount) {
            throw new ApiException(400, "INVALID_RULES", (type == RuleType.KEYWORD ? "blockedKeywords" : "blockedChannels") + " can have at most " + maxCount + " entries.");
        }
        for (JsonNode entry : node) {
            if (!entry.isTextual()) {
                throw new ApiException(400, "INVALID_RULES", "Every blocklist entry must be a string.");
            }
            String value = entry.asText().trim();
            if (value.isEmpty()) {
                continue;
            }
            if (value.length() > maxLength) {
                throw new ApiException(400, "INVALID_RULES", "Blocklist entries must be at most " + maxLength + " characters.");
            }
            String normalized = type == RuleType.KEYWORD
                    ? VideoMetadata.normalizeKeyword(value)
                    : VideoMetadata.normalizeChannel(value);
            if (normalized.isEmpty()) {
                throw new ApiException(400, "INVALID_RULES", "Blocklist entry '" + value + "' is not valid.");
            }
            target.putIfAbsent(normalized, value);
        }
    }

    public record ProfileView(
            long id,
            long accountId,
            String accountUsername,
            String name,
            ProfileType profileType,
            AgeTier ageTier,
            boolean pinProtected,
            boolean hasUpstreamToken,
            QolSettings qol,
            List<String> blockedKeywords,
            List<String> blockedChannels,
            String createdAt,
            String updatedAt
    ) {
    }

    public record ProxyProfile(Profile profile, ProfilePolicy policy, QolSettings qol, String upstreamToken) {
    }
}
