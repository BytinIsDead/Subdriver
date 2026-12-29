package com.subdriver;

import com.subdriver.config.AppConfig;
import com.subdriver.db.Database;
import com.subdriver.discovery.MdnsAdvertiser;
import com.subdriver.repository.AccountRepository;
import com.subdriver.repository.ProfileRepository;
import com.subdriver.repository.ProgressRepository;
import com.subdriver.repository.TokenRepository;
import com.subdriver.repository.UpstreamInstanceRepository;
import com.subdriver.riff.BandcampClient;
import com.subdriver.riff.PipedMusicClient;
import com.subdriver.riff.RiffService;
import com.subdriver.riff.SoundCloudClient;
import com.subdriver.security.AuthService;
import com.subdriver.security.PasswordHasher;
import com.subdriver.service.AgeRatingFilter;
import com.subdriver.service.PipedPassthroughProxy;
import com.subdriver.service.ProfileService;
import com.subdriver.service.QolFilter;
import com.subdriver.service.UpstreamService;
import com.subdriver.web.Router;
import com.subdriver.youtube.YouTubeClient;
import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Composition root. Builds the database, services, proxy, and Javalin server.
 */
public final class SubdriverApp implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(SubdriverApp.class);

    private final Javalin app;
    private final Database database;
    private final ExecutorService httpExecutor;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private MdnsAdvertiser mdns;

    private SubdriverApp(AppConfig config, YouTubeClient youtubeOverride) {
        this.database = Database.open(config.databasePath());
        this.httpExecutor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            HttpClient httpClient = HttpClient.newBuilder()
                    .connectTimeout(config.upstreamConnectTimeout())
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .executor(httpExecutor)
                    .build();

            AccountRepository accounts = new AccountRepository(database);
            ProfileRepository profiles = new ProfileRepository(database);
            TokenRepository tokens = new TokenRepository(database);
            ProgressRepository progress = new ProgressRepository(database);
            UpstreamInstanceRepository instances = new UpstreamInstanceRepository(database);

            PasswordHasher hasher = new PasswordHasher();
            AuthService auth = new AuthService(accounts, profiles, tokens, hasher, Duration.ofDays(config.tokenTtlDays()));
            ProfileService profileService = new ProfileService(profiles, accounts, hasher);
            UpstreamService upstreamService = new UpstreamService(instances, httpClient, config.healthCheckTimeout());
            upstreamService.seedFromConfig(config.upstreamUrls());

            AgeRatingFilter ageFilter = new AgeRatingFilter();
            YouTubeClient youtube = youtubeOverride != null
                    ? youtubeOverride
                    : new YouTubeClient(httpClient, config.upstreamRequestTimeout());
            PipedPassthroughProxy proxy = new PipedPassthroughProxy(
                    httpClient,
                    instances,
                    profileService,
                    ageFilter,
                    new QolFilter(),
                    progress,
                    config.upstreamRequestTimeout(),
                    youtube
            );
            String riffUserAgent = "Subdriver/" + AppConfig.VERSION + " (+https://github.com/BytinIsDead/Subdriver)";
            RiffService riff = new RiffService(
                    httpClient,
                    config.upstreamRequestTimeout(),
                    riffUserAgent,
                    new PipedMusicClient(httpClient, instances, config.upstreamRequestTimeout(), riffUserAgent, youtube),
                    new SoundCloudClient(httpClient, config.upstreamRequestTimeout(), riffUserAgent,
                            config.soundCloudClientId(), config.soundCloudClientSecret()),
                    new BandcampClient(httpClient, config.upstreamRequestTimeout(), riffUserAgent),
                    profileService,
                    ageFilter
            );
            Router.Dependencies dependencies = new Router.Dependencies(
                    config, auth, profileService, progress, upstreamService, proxy, riff
            );

            this.app = Javalin.create(javalinConfig -> {
                javalinConfig.jetty.host = config.host();
                javalinConfig.jetty.port = config.port();
                Router.configure(javalinConfig, dependencies);
            });
        } catch (RuntimeException e) {
            httpExecutor.shutdownNow();
            database.close();
            throw e;
        }
    }

    public static SubdriverApp start(AppConfig config) {
        return start(config, null);
    }

    /** Test seam: lets a test supply a YouTube client that points at a local fake server. */
    static SubdriverApp start(AppConfig config, YouTubeClient youtubeOverride) {
        SubdriverApp instance = new SubdriverApp(config, youtubeOverride);
        try {
            instance.app.start();
        } catch (RuntimeException e) {
            instance.close();
            throw e;
        }
        if (config.mdnsEnabled()) {
            try {
                instance.mdns = MdnsAdvertiser.start(config.host(), instance.app.port());
            } catch (IOException | RuntimeException e) {
                log.warn("mDNS advertisement is off: {}", e.getMessage());
            }
        }
        return instance;
    }

    /** The actual bound port. Useful when the configured port is 0. */
    public int port() {
        return app.port();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            if (mdns != null) {
                mdns.close();
            }
            app.stop();
        } finally {
            httpExecutor.shutdownNow();
            database.close();
        }
    }
}
