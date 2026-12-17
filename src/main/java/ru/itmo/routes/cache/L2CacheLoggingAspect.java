package ru.itmo.routes.cache;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import ru.itmo.routes.cache.L2CacheStatsService.Snapshot;

/**
 * AOP-аспект логирования статистики использования L2 JPA Cache (cache hits / cache misses)
 * вокруг бизнес-операций сервисного слоя. Оборачивает транзакционный прокси, чтобы учитывать
 * записи в кэш, выполняемые при фиксации транзакции.
 */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class L2CacheLoggingAspect {
    private static final Logger LOG = LoggerFactory.getLogger(L2CacheLoggingAspect.class);

    private final L2CacheStatsService cacheStats;

    public L2CacheLoggingAspect(L2CacheStatsService cacheStats) {
        this.cacheStats = cacheStats;
    }

    @Around("execution(public * ru.itmo.routes.service.RouteService.*(..))"
            + " || execution(public * ru.itmo.routes.service.ReferenceService.*(..))"
            + " || execution(public * ru.itmo.routes.service.OperationService.*(..))"
            + " || execution(public * ru.itmo.routes.service.ImportService.*(..))")
    public Object logCacheStatistics(ProceedingJoinPoint joinPoint) throws Throwable {
        if (!cacheStats.isLoggingEnabled()) {
            return joinPoint.proceed();
        }
        Snapshot before = cacheStats.snapshot();
        try {
            return joinPoint.proceed();
        } finally {
            Snapshot after = cacheStats.snapshot();
            long hitDelta = Math.max(0L, after.hits() - before.hits());
            long missDelta = Math.max(0L, after.misses() - before.misses());
            long putDelta = Math.max(0L, after.puts() - before.puts());
            LOG.info("L2 JPA Cache [{}.{}]: cache hits={} (+{}), cache misses={} (+{}), puts={} (+{})",
                    joinPoint.getSignature().getDeclaringType().getSimpleName(),
                    joinPoint.getSignature().getName(),
                    after.hits(), hitDelta,
                    after.misses(), missDelta,
                    after.puts(), putDelta);
        }
    }
}
