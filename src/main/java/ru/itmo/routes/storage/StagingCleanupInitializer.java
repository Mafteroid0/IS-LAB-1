package ru.itmo.routes.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
public class StagingCleanupInitializer {
    private static final Logger LOG = LoggerFactory.getLogger(StagingCleanupInitializer.class);

    private final ImportStorage storage;

    public StagingCleanupInitializer(ImportStorage storage) {
        this.storage = storage;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void cleanupOrphanedStagingFiles() {
        int removed = storage.cleanupStaging();
        if (removed > 0) {
            LOG.info("Удалено незавершённых staging-объектов импорта при запуске: {}", removed);
        }
    }
}
