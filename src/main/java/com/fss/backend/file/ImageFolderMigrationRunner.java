package com.fss.backend.file;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Runs {@link ImageFolderMigration} once and stops the process. It only exists when the process is started with
 * {@code -Dapp.image-folder-migration.mode=dry-run|apply|revert}, which is done by hand in a one-off process next
 * to the running site (see docs/deploy-heroku-mongodb-r2.md); the web process never sets it.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
@ConditionalOnProperty(name = "app.image-folder-migration.mode")
class ImageFolderMigrationRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(ImageFolderMigrationRunner.class);

    private final ImageFolderMigration migration;
    private final ConfigurableApplicationContext context;
    private final String mode;

    ImageFolderMigrationRunner(ImageFolderMigration migration, ConfigurableApplicationContext context,
                               @Value("${app.image-folder-migration.mode}") String mode) {
        this.migration = migration;
        this.context = context;
        this.mode = mode;
    }

    @Override
    public void run(ApplicationArguments args) {
        int exitCode = 0;
        try {
            ImageFolderMigration.Report report = migration.run(ImageFolderMigration.Mode.of(mode));
            // One line that is easy to find in the output of the one-off process.
            log.info("IMAGE FOLDER MIGRATION REPORT mode={} files={} moved={} skipped={} bytes={} rewritten={} leftovers={} problems={}",
                    report.mode(), report.files(), report.moved(), report.skipped(), report.bytes(), report.rewritten(),
                    report.leftovers(), report.problems().size());
        } catch (RuntimeException ex) {
            log.warn("Image folder migration stopped. Running it again continues where it stopped.", ex);
            exitCode = 1;
        }
        int code = exitCode;
        System.exit(SpringApplication.exit(context, () -> code));
    }
}
