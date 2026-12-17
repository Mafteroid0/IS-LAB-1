package ru.itmo.routes.cache;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.persistence.Cache;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.infinispan.hibernate.cache.v62.InfinispanRegionFactory;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import ru.itmo.routes.dto.Requests.CoordinatesInput;
import ru.itmo.routes.dto.Requests.LocationInput;
import ru.itmo.routes.dto.Requests.RouteInput;
import ru.itmo.routes.dto.Views.Coordinate;
import ru.itmo.routes.dto.Views.Place;
import ru.itmo.routes.dto.Views.RouteView;
import ru.itmo.routes.model.Coordinates;
import ru.itmo.routes.model.Location;
import ru.itmo.routes.model.Route;
import ru.itmo.routes.model.State;
import ru.itmo.routes.service.ReferenceService;
import ru.itmo.routes.service.RouteService;
import ru.itmo.routes.service.WriteCoordinator;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:l2cachetest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.sql.init.mode=always",
        "spring.sql.init.schema-locations=classpath:h2-schema.sql",
        "spring.jpa.hibernate.ddl-auto=none"
})
class L2CacheIntegrationTest {
    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired RouteService routeService;
    @Autowired ReferenceService referenceService;
    @Autowired WriteCoordinator writeCoordinator;
    @Autowired L2CacheStatsService cacheStats;

    @Test
    void cachesDomainEntitiesInInfinispanExcludesStateAndSwitchesAopLoggingAtRuntime() {
        SessionFactory sessionFactory = entityManagerFactory.unwrap(SessionFactory.class);
        assertInstanceOf(InfinispanRegionFactory.class, sessionFactory.getSessionFactoryOptions().getServiceRegistry()
                .getService(org.hibernate.cache.spi.RegionFactory.class));

        Logger aspectLogger = (Logger) LoggerFactory.getLogger(L2CacheLoggingAspect.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        aspectLogger.addAppender(appender);
        try {
            cacheStats.setLoggingEnabled(false);

            CoordinatesInput cInput = new CoordinatesInput();
            cInput.x = 12.5f;
            cInput.y = 34.5f;
            Coordinate createdCoord = referenceService.createCoordinates(cInput);

            LocationInput lInput = new LocationInput();
            lInput.x = 1.0f;
            lInput.y = 2.0f;
            lInput.z = 3;
            lInput.name = "Кронверкский";
            Place createdLoc = referenceService.createLocation(lInput);

            RouteInput rInput = new RouteInput();
            rInput.name = "Маршрут L2";
            rInput.coordinatesId = Long.parseLong(createdCoord.id());
            rInput.toId = Long.parseLong(createdLoc.id());
            rInput.distance = 15.0f;
            rInput.rating = 4.5f;
            RouteView createdRoute = routeService.create(rInput);
            long routeId = Long.parseLong(createdRoute.id());

            // При выключенном флаге AOP-аспект не пишет сообщений
            assertTrue(appender.list.isEmpty());

            // Очистим L2-кэш и статистику, чтобы точно измерить сначала промахи, затем попадания.
            // Ждём смену миллисекунды системных часов, так как PutFromLoadValidator в Infinispan требует
            // строго txTimestamp > regionInvalidationTimestamp после evictAll().
            Cache jpaCache = entityManagerFactory.getCache();
            jpaCache.evictAll();
            long evictedAt = System.currentTimeMillis();
            while (System.currentTimeMillis() <= evictedAt) {
                Thread.onSpinWait();
            }
            sessionFactory.getStatistics().clear();

            cacheStats.setLoggingEnabled(true);

            // Первое чтение после очистки кэша -> cache misses и заполнение регионов Infinispan
            RouteView firstRead = routeService.get(routeId);
            assertEquals("Маршрут L2", firstRead.name());
            L2CacheStatsService.Snapshot afterFirst = cacheStats.snapshot();
            assertTrue(afterFirst.misses() >= 1, "Expected L2 cache miss on cold read: " + afterFirst);
            assertTrue(afterFirst.puts() >= 1, "Expected L2 cache put on cold read: " + afterFirst);

            assertTrue(jpaCache.contains(Route.class, routeId));
            assertTrue(jpaCache.contains(Coordinates.class, Long.parseLong(createdCoord.id())));
            assertTrue(jpaCache.contains(Location.class, Long.parseLong(createdLoc.id())));

            // Служебная строка глобальной блокировки rl_state не должна попадать в L2-кэш
            writeCoordinator.revision();
            assertFalse(jpaCache.contains(State.class, 1));

            // Второе чтение в новой транзакции -> cache hits в Infinispan без промахов
            RouteView secondRead = routeService.get(routeId);
            assertEquals("Маршрут L2", secondRead.name());
            L2CacheStatsService.Snapshot afterSecond = cacheStats.snapshot();
            assertTrue(afterSecond.hits() > afterFirst.hits(),
                    "Expected L2 cache hit count to grow: before=" + afterFirst + ", after=" + afterSecond);
            assertEquals(afterFirst.misses(), afterSecond.misses(),
                    "Expected zero new cache misses on warm read");

            assertEquals(2, appender.list.size());
            String secondLog = appender.list.get(1).getFormattedMessage();
            assertTrue(secondLog.contains("RouteService.get"), secondLog);
            assertTrue(secondLog.contains("cache hits="), secondLog);
            assertTrue(secondLog.contains("cache misses="), secondLog);

            // Отключаем логирование на лету — новые вызовы больше не логируются аспектом
            cacheStats.setLoggingEnabled(false);
            routeService.get(routeId);
            assertEquals(2, appender.list.size());
        } finally {
            aspectLogger.detachAppender(appender);
            cacheStats.setLoggingEnabled(false);
        }
    }
}
