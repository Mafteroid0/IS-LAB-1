package ru.itmo.routes.config;

import com.alibaba.druid.pool.DruidDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import javax.sql.DataSource;
import java.io.IOException;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class DataSourceConfigTest {
    @Test
    void bindsDruidConnectionPoolParametersFromApplicationYaml() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class))
                .withUserConfiguration(DataSourceConfig.class)
                .withInitializer(context -> sources.forEach(
                        source -> context.getEnvironment().getPropertySources().addLast(source)));

        runner.run(context -> {
            DataSource bean = context.getBean(DataSource.class);
            DruidDataSource druid = assertInstanceOf(DruidDataSource.class, bean);
            assertEquals("org.postgresql.Driver", druid.getDriverClassName());
            assertEquals(2, druid.getInitialSize());
            assertEquals(2, druid.getMinIdle());
            assertEquals(20, druid.getMaxActive());
            assertEquals(5000L, druid.getMaxWait());
            assertEquals(3000, druid.getConnectTimeout());
            assertEquals(15000, druid.getSocketTimeout());
            assertEquals(60000L, druid.getTimeBetweenEvictionRunsMillis());
            assertEquals(300000L, druid.getMinEvictableIdleTimeMillis());
            assertEquals(900000L, druid.getMaxEvictableIdleTimeMillis());
            assertEquals("SELECT 1", druid.getValidationQuery());
            assertEquals(2, druid.getValidationQueryTimeout());
            assertTrue(druid.isTestWhileIdle());
            assertTrue(druid.isTestOnBorrow());
            assertFalse(druid.isTestOnReturn());
            assertTrue(druid.isKeepAlive());
            assertFalse(druid.isPoolPreparedStatements());
            assertEquals(0, druid.getConnectionErrorRetryAttempts());
            assertEquals(2000L, druid.getTimeBetweenConnectErrorMillis());
            assertTrue(druid.isFailFast());
        });
    }

    @Test
    void hikariCpIsExcludedFromClasspath() {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.zaxxer.hikari.HikariDataSource"));
    }
}
