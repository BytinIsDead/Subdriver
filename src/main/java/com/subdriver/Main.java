package com.subdriver;

import com.subdriver.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Command-line entry point. */
public final class Main {
    private static final Logger log = LoggerFactory.getLogger(Main.class);

    private Main() {
    }

    public static void main(String[] args) {
        AppConfig config;
        try {
            config = AppConfig.fromEnv();
        } catch (IllegalArgumentException e) {
            log.error("Invalid environment configuration: {}", e.getMessage());
            System.exit(2);
            return;
        }

        try {
            SubdriverApp app = SubdriverApp.start(config);
            Runtime.getRuntime().addShutdownHook(new Thread(app::close, "subdriver-shutdown"));
            log.info("{} {} is listening on http://{}:{} (admin dashboard: /admin/)",
                    AppConfig.NAME, AppConfig.VERSION, config.host(), app.port());
        } catch (Exception e) {
            log.error("Subdriver failed to start.", e);
            System.exit(1);
        }
    }
}
