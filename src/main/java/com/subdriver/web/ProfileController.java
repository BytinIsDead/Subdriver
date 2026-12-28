package com.subdriver.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.subdriver.security.AuthPrincipal;
import com.subdriver.security.AuthService;
import com.subdriver.service.ProfileService;
import io.javalin.http.Context;

/** /subdriver/api/profiles/* routes. */
public final class ProfileController {
    private final AuthService auth;
    private final ProfileService profiles;

    public ProfileController(AuthService auth, ProfileService profiles) {
        this.auth = auth;
        this.profiles = profiles;
    }

    public void list(Context ctx) {
        AuthPrincipal principal = RequestSupport.principal(ctx, auth);
        RequestSupport.json(ctx, 200, profiles.list(principal));
    }

    public void create(Context ctx) {
        AuthPrincipal principal = RequestSupport.principal(ctx, auth);
        ObjectNode body = RequestSupport.objectBody(ctx);
        RequestSupport.json(ctx, 201, profiles.create(principal, body));
    }

    public void get(Context ctx) {
        AuthPrincipal principal = RequestSupport.principal(ctx, auth);
        long id = RequestSupport.pathId(ctx, "PROFILE_NOT_FOUND", "Profile not found.");
        RequestSupport.json(ctx, 200, profiles.get(principal, id));
    }

    public void update(Context ctx) {
        AuthPrincipal principal = RequestSupport.principal(ctx, auth);
        long id = RequestSupport.pathId(ctx, "PROFILE_NOT_FOUND", "Profile not found.");
        ObjectNode body = RequestSupport.objectBody(ctx);
        RequestSupport.json(ctx, 200, profiles.update(principal, id, body));
    }

    public void delete(Context ctx) {
        AuthPrincipal principal = RequestSupport.principal(ctx, auth);
        long id = RequestSupport.pathId(ctx, "PROFILE_NOT_FOUND", "Profile not found.");
        profiles.delete(principal, id);
        ctx.status(204);
    }
}
