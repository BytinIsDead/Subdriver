package com.subdriver.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.subdriver.config.AppConfig;
import com.subdriver.model.Account;
import com.subdriver.model.AccountRole;
import com.subdriver.model.HealthStatus;
import com.subdriver.model.UpstreamInstance;
import com.subdriver.security.AuthPrincipal;
import com.subdriver.security.AuthService;
import com.subdriver.service.ProfileService;
import com.subdriver.service.UpstreamService;
import io.javalin.http.Context;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** /subdriver/api/admin/* routes. Every route needs an account-scoped ADMIN token. */
public final class AdminController {
    private final AuthService auth;
    private final ProfileService profiles;
    private final UpstreamService upstream;

    public AdminController(AuthService auth, ProfileService profiles, UpstreamService upstream) {
        this.auth = auth;
        this.profiles = profiles;
        this.upstream = upstream;
    }

    public void overview(Context ctx) {
        AuthPrincipal principal = RequestSupport.adminAccount(ctx, auth);
        List<UpstreamInstance> instances = upstream.list();
        long up = instances.stream().filter(i -> i.healthStatus() == HealthStatus.UP).count();
        long down = instances.stream().filter(i -> i.healthStatus() == HealthStatus.DOWN).count();
        long enabled = instances.stream().filter(UpstreamInstance::enabled).count();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", AppConfig.NAME);
        body.put("version", AppConfig.VERSION);
        body.put("adminUsername", principal.account().username());
        body.put("accountCount", auth.listAccounts().size());
        body.put("profileCount", profiles.count());
        body.put("instanceCount", instances.size());
        body.put("enabledInstanceCount", enabled);
        body.put("instancesUp", up);
        body.put("instancesDown", down);
        body.put("instancesUnknown", instances.size() - up - down);
        RequestSupport.json(ctx, 200, body);
    }

    public void accounts(Context ctx) {
        RequestSupport.adminAccount(ctx, auth);
        Map<Long, List<ProfileService.ProfileView>> byAccount = new HashMap<>();
        for (ProfileService.ProfileView profile : profiles.listAll()) {
            byAccount.computeIfAbsent(profile.accountId(), key -> new ArrayList<>()).add(profile);
        }
        List<AccountView> views = new ArrayList<>();
        for (Account account : auth.listAccounts()) {
            views.add(new AccountView(
                    account.id(),
                    account.username(),
                    account.role(),
                    account.createdAt(),
                    account.updatedAt(),
                    byAccount.getOrDefault(account.id(), List.of())
            ));
        }
        RequestSupport.json(ctx, 200, Map.of("accounts", views));
    }

    public void createAccount(Context ctx) {
        AuthPrincipal actor = RequestSupport.adminAccount(ctx, auth);
        ObjectNode body = RequestSupport.objectBody(ctx);
        String username = RequestSupport.optionalText(body, "username", "INVALID_USERNAME");
        JsonNode passwordNode = body.get("password");
        String password = passwordNode != null && passwordNode.isTextual() ? passwordNode.asText() : null;
        AccountRole role = AuthService.parseRole(RequestSupport.optionalText(body, "role", "INVALID_ROLE"));
        Account account = auth.register(username, password, role, actor);
        RequestSupport.json(ctx, 201, account);
    }

    public void listInstances(Context ctx) {
        RequestSupport.adminAccount(ctx, auth);
        RequestSupport.json(ctx, 200, upstream.list());
    }

    public void createInstance(Context ctx) {
        RequestSupport.adminAccount(ctx, auth);
        ObjectNode body = RequestSupport.objectBody(ctx);
        UpstreamService.InstanceInput input = new UpstreamService.InstanceInput(
                optionalText(body, "name"),
                optionalText(body, "baseUrl"),
                optionalInteger(body, "priority"),
                optionalBoolean(body, "enabled")
        );
        RequestSupport.json(ctx, 201, upstream.create(input));
    }

    public void updateInstance(Context ctx) {
        RequestSupport.adminAccount(ctx, auth);
        long id = RequestSupport.pathId(ctx, "INSTANCE_NOT_FOUND", "Upstream instance not found.");
        ObjectNode body = RequestSupport.objectBody(ctx);
        UpstreamService.InstanceInput input = new UpstreamService.InstanceInput(
                optionalText(body, "name"),
                optionalText(body, "baseUrl"),
                optionalInteger(body, "priority"),
                optionalBoolean(body, "enabled")
        );
        RequestSupport.json(ctx, 200, upstream.update(id, input));
    }

    public void deleteInstance(Context ctx) {
        RequestSupport.adminAccount(ctx, auth);
        long id = RequestSupport.pathId(ctx, "INSTANCE_NOT_FOUND", "Upstream instance not found.");
        upstream.delete(id);
        ctx.status(204);
    }

    public void checkInstance(Context ctx) {
        RequestSupport.adminAccount(ctx, auth);
        long id = RequestSupport.pathId(ctx, "INSTANCE_NOT_FOUND", "Upstream instance not found.");
        RequestSupport.json(ctx, 200, upstream.check(id));
    }

    public void checkAllInstances(Context ctx) {
        RequestSupport.adminAccount(ctx, auth);
        RequestSupport.json(ctx, 200, Map.of("instances", upstream.checkAll()));
    }

    private static String optionalText(ObjectNode body, String field) {
        if (!body.has(field) || body.get(field).isNull()) {
            return null;
        }
        JsonNode node = body.get(field);
        if (!node.isTextual()) {
            throw new ApiException(400, "INVALID_FIELD", field + " must be a string.");
        }
        return node.asText().trim();
    }

    private static Integer optionalInteger(ObjectNode body, String field) {
        if (!body.has(field) || body.get(field).isNull()) {
            return null;
        }
        JsonNode node = body.get(field);
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new ApiException(400, "INVALID_FIELD", field + " must be an integer.");
        }
        return node.asInt();
    }

    private static Boolean optionalBoolean(ObjectNode body, String field) {
        if (!body.has(field) || body.get(field).isNull()) {
            return null;
        }
        JsonNode node = body.get(field);
        if (!node.isBoolean()) {
            throw new ApiException(400, "INVALID_FIELD", field + " must be true or false.");
        }
        return node.asBoolean();
    }

    public record AccountView(
            long id,
            String username,
            AccountRole role,
            String createdAt,
            String updatedAt,
            List<ProfileService.ProfileView> profiles
    ) {
    }
}
