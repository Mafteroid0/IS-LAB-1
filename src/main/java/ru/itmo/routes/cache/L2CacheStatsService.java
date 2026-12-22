package ru.itmo.routes.cache;

import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.itmo.routes.dto.Views.CacheStatsView;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Управляет режимом логирования статистики L2 JPA Cache (Infinispan) и предоставляет
 * доступ к счётчикам попаданий и промахов Hibernate {@link Statistics}.
 */
@Service
public class L2CacheStatsService {
    private static final Logger LOG = LoggerFactory.getLogger(L2CacheStatsService.class);

    private final ObjectProvider<EntityManagerFactory> entityManagerFactory;
    private final AtomicBoolean loggingEnabled;

    public L2CacheStatsService(ObjectProvider<EntityManagerFactory> entityManagerFactory,
                               @Value("${app.cache.stats-logging-enabled:false}") boolean initialEnabled) {
        this.entityManagerFactory = entityManagerFactory;
        this.loggingEnabled = new AtomicBoolean(initialEnabled);
    }

    public boolean isLoggingEnabled() {
        return loggingEnabled.get();
    }

    public CacheStatsView setLoggingEnabled(boolean enabled) {
        boolean previous = loggingEnabled.getAndSet(enabled);
        if (previous != enabled) {
            LOG.info("Логирование статистики L2 JPA Cache {}", enabled ? "включено" : "отключено");
        }
        return status();
    }

    public Snapshot snapshot() {
        EntityManagerFactory emf = entityManagerFactory.getIfAvailable();
        if (emf == null) {
            return new Snapshot(0, 0, 0);
        }
        Statistics statistics = emf.unwrap(SessionFactory.class).getStatistics();
        return new Snapshot(
                statistics.getSecondLevelCacheHitCount(),
                statistics.getSecondLevelCacheMissCount(),
                statistics.getSecondLevelCachePutCount());
    }

    public CacheStatsView status() {
        Snapshot current = snapshot();
        return new CacheStatsView(loggingEnabled.get(), current.hits(), current.misses(), current.puts());
    }

    public record Snapshot(long hits, long misses, long puts) {
    }
}
