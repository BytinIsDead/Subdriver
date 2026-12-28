package com.subdriver.web;

import com.subdriver.config.AppConfig;
import com.subdriver.repository.ProgressRepository;
import com.subdriver.riff.RiffService;
import com.subdriver.security.AuthPrincipal;
import com.subdriver.security.AuthService;
import com.subdriver.service.PipedPassthroughProxy;
import com.subdriver.service.ProfileService;
import com.subdriver.service.UpstreamService;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.staticfiles.Location;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wires /subdriver/api/*, /admin static files, and the Piped passthrough routes.
 */
public final class Router {
    private static final Logger log = LoggerFactory.getLogger(Router.class);
    private static final String ERROR_CODE_ATTRIBUTE = "subdriver.error.code";
    private static final String ERROR_MESSAGE_ATTRIBUTE = "subdriver.error.message";

    private Router() {
    }

    public static void configure(JavalinConfig config, Dependencies deps) {
        config.concurrency.useVirtualThreads = true;
        config.startup.showJavalinBanner = false;
        config.http.maxRequestSize = deps.config().maxRequestSizeBytes();

        // Bundled dashboard: index.html, app.js, styles.css, favicon.svg.
        config.staticFiles.add(staticFiles -> {
            staticFiles.hostedPath = "/admin";
            staticFiles.directory = "/admin";
            staticFiles.location = Location.CLASSPATH;
        });

        AuthService auth = deps.auth();
        AuthController authController = new AuthController(auth);
        PublicController publicController = new PublicController(auth);
        AdminController adminController = new AdminController(auth, deps.profiles(), deps.upstream());
        ProfileController profileController = new ProfileController(auth, deps.profiles());
        ProgressController progressController = new ProgressController(auth, deps.progress());

        config.routes.get("/healthz", publicController::healthz);
        config.routes.get("/", ctx -> ctx.redirect("/admin/index.html"));
        config.routes.get("/favicon.ico", ctx -> ctx.status(204));
        config.routes.get("/admin", ctx -> ctx.redirect("/admin/index.html"));

        // Public status.
        config.routes.get("/subdriver/api/status", publicController::status);

        // Authentication.
        config.routes.post("/subdriver/api/auth/register", authController::register);
        config.routes.post("/subdriver/api/auth/login", authController::login);
        config.routes.get("/subdriver/api/auth/me", authController::me);
        config.routes.post("/subdriver/api/auth/logout", authController::logout);

        // Profiles (household profiles, PINs, upstream tokens, blocklists, QoL switches).
        config.routes.get("/subdriver/api/profiles", profileController::list);
        config.routes.post("/subdriver/api/profiles", profileController::create);
        config.routes.get("/subdriver/api/profiles/{id}", profileController::get);
        config.routes.patch("/subdriver/api/profiles/{id}", profileController::update);
        config.routes.delete("/subdriver/api/profiles/{id}", profileController::delete);

        // Cross-device playback progress.
        config.routes.get("/subdriver/api/progress", progressController::list);
        config.routes.put("/subdriver/api/progress/{videoId}", progressController::put);
        config.routes.get("/subdriver/api/progress/{videoId}", progressController::get);
        config.routes.delete("/subdriver/api/progress/{videoId}", progressController::delete);

        // Admin management API.
        config.routes.get("/subdriver/api/admin/overview", adminController::overview);
        config.routes.get("/subdriver/api/admin/accounts", adminController::accounts);
        config.routes.post("/subdriver/api/admin/accounts", adminController::createAccount);
        config.routes.get("/subdriver/api/admin/instances", adminController::listInstances);
        config.routes.post("/subdriver/api/admin/instances", adminController::createInstance);
        config.routes.post("/subdriver/api/admin/instances/check", adminController::checkAllInstances);
        config.routes.patch("/subdriver/api/admin/instances/{id}", adminController::updateInstance);
        config.routes.delete("/subdriver/api/admin/instances/{id}", adminController::deleteInstance);
        config.routes.post("/subdriver/api/admin/instances/{id}/check", adminController::checkInstance);

        // Riff music API (YouTube Music, SoundCloud, Bandcamp).
        RiffController riffController = new RiffController(deps.riff(), auth);
        config.routes.get("/riff/v1/sources", riffController::sources);
        config.routes.get("/riff/v1/search", riffController::search);
        config.routes.get("/riff/v1/tracks/{source}/{id}", riffController::track);
        config.routes.get("/riff/v1/stream/{source}/{id}", riffController::stream);

        // Piped-compatible passthrough. Register these last so management routes win.
        PipedPassthroughProxy proxy = deps.proxy();
        Handler passthrough = ctx -> {
            AuthPrincipal principal = RequestSupport.principal(ctx, auth);
            if (principal.profile() == null) {
                throw new ApiException(401, "PROFILE_TOKEN_REQUIRED",
                        "Piped routes require a profile token. Sign in with profileId (and PIN) to get one.");
            }
            proxy.handle(ctx, principal.profile().id());
        };
        // GET routes follow the Piped Backend route table (ServerLauncher). A root GET wildcard
        // would shadow Javalin's static file handler, because static files are served only when
        // no route matches.
        for (String exact : new String[]{
                "/search", "/suggestions", "/opensearch/suggestions", "/feed", "/feed/rss",
                "/feed/unauthenticated/rss", "/trending", "/subscriptions", "/healthcheck",
                "/config", "/version", "/dearrow", "/channels/tabs"
        }) {
            config.routes.get(exact, passthrough);
        }
        for (String prefix : new String[]{
                "/streams", "/channel", "/c", "/user", "/@", "/playlists", "/nextpage",
                "/feed", "/subscriptions", "/sponsors", "/clips", "/comments", "/rss"
        }) {
            config.routes.get(prefix + "/*", passthrough);
        }
        // Piped is read-mostly, but keep other methods generic so future write endpoints pass through.
        config.routes.post("/*", passthrough);
        config.routes.put("/*", passthrough);
        config.routes.patch("/*", passthrough);
        config.routes.delete("/*", passthrough);

        // JSON error handling for API and passthrough failures.
        config.routes.exception(ApiException.class, (e, ctx) -> {
            // Javalin runs error(404) after an exception handler that sets status 404. Keep the specific
            // API error code in request attributes so the error handler can write the right body.
            ctx.attribute(ERROR_CODE_ATTRIBUTE, e.code());
            ctx.attribute(ERROR_MESSAGE_ATTRIBUTE, e.getMessage());
            if (ctx.res().isCommitted()) {
                log.warn("API error after the response started for {} {}: {} ({})",
                        ctx.method(), ctx.path(), e.getMessage(), e.code());
                return;
            }
            RequestSupport.error(ctx, e.status(), e.code(), e.getMessage());
        });
        config.routes.exception(Exception.class, (e, ctx) -> {
            log.error("Unhandled error for {} {}", ctx.method(), ctx.path(), e);
            if (!ctx.res().isCommitted()) {
                RequestSupport.error(ctx, 500, "INTERNAL_ERROR", "An unexpected server error occurred.");
            }
        });
        config.routes.error(404, ctx -> errorResponse(ctx, 404, "NOT_FOUND", "No such endpoint."));
        config.routes.error(405, ctx -> errorResponse(ctx, 405, "METHOD_NOT_ALLOWED", "That method is not allowed for this route."));
        config.routes.error(413, ctx -> errorResponse(ctx, 413, "PAYLOAD_TOO_LARGE", "The request body is too large."));
    }

    private static void errorResponse(Context ctx, int status, String defaultCode, String defaultMessage) {
        String code = ctx.attribute(ERROR_CODE_ATTRIBUTE);
        String message = ctx.attribute(ERROR_MESSAGE_ATTRIBUTE);
        RequestSupport.error(ctx, status, code == null ? defaultCode : code, message == null ? defaultMessage : message);
    }

    public record Dependencies(
            AppConfig config,
            AuthService auth,
            ProfileService profiles,
            ProgressRepository progress,
            UpstreamService upstream,
            PipedPassthroughProxy proxy,
            RiffService riff
    ) {
    }
}
