package com.subdriver.model;

/** Safe profile view used by the API and the proxy. Secrets are reduced to boolean flags. */
public record Profile(
        long id,
        long accountId,
        String name,
        ProfileType profileType,
        AgeTier ageTier,
        boolean pinProtected,
        boolean hasUpstreamToken,
        QolSettings qol,
        String createdAt,
        String updatedAt
) {
}
