package com.subdriver.security;

import com.subdriver.model.Account;
import com.subdriver.model.Profile;

/**
 * The caller behind a bearer token. {@code profile} is null for account-scoped tokens.
 */
public record AuthPrincipal(long tokenId, Account account, Profile profile, String expiresAt) {
    public boolean isProfileScoped() {
        return profile != null;
    }
}
