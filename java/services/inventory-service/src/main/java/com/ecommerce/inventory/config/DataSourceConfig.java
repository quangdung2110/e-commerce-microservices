package com.ecommerce.inventory.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Bulkhead connection pools: isolates the HTTP command path ({@code HikariPool-API}) from
 * background projection, readiness, sequencing and reconciliation workers
 * ({@code HikariPool-Worker}). Both pools share one {@link AbstractRoutingDataSource} so
 * Spring's single {@code DataSourceTransactionManager} binds transactions cleanly per pool.
 */
@Configuration
public class DataSourceConfig {

    private final List<HikariDataSource> managedPools = new ArrayList<>();

    @Bean
    @Primary
    public DataSource dataSource(Environment env, InventoryProperties properties,
                                 ObjectProvider<MeterRegistry> meters) {
        String url = env.getRequiredProperty("spring.datasource.url");
        String username = env.getProperty("spring.datasource.username");
        String password = env.getProperty("spring.datasource.password");
        String driver = env.getProperty("spring.datasource.driver-class-name", "org.postgresql.Driver");
        int apiMaxPool = env.getProperty("spring.datasource.hikari.maximum-pool-size", Integer.class, 24);
        int apiMinIdle = env.getProperty("spring.datasource.hikari.minimum-idle", Integer.class, 4);
        long apiConnTimeout = env.getProperty("spring.datasource.hikari.connection-timeout", Long.class, 3000L);
        long maxLifetime = env.getProperty("spring.datasource.hikari.max-lifetime", Long.class, 1200000L);
        String isolation = env.getProperty("spring.datasource.hikari.transaction-isolation", "TRANSACTION_READ_COMMITTED");

        MeterRegistry registry = meters.getIfAvailable();

        HikariDataSource apiPool = buildPool("HikariPool-API", url, username, password, driver,
                apiMaxPool, Math.min(apiMinIdle, apiMaxPool), apiConnTimeout, maxLifetime, isolation,
                "SET lock_timeout = '" + properties.command().lockTimeout().toMillis() + "ms'", registry);

        int workerMaxPool = properties.workers().dbPoolSize();
        HikariDataSource workerPool = buildPool("HikariPool-Worker", url, username, password, driver,
                workerMaxPool, Math.min(2, workerMaxPool), Math.max(apiConnTimeout, 5000L), maxLifetime, isolation,
                null, registry);

        managedPools.add(apiPool);
        managedPools.add(workerPool);

        AbstractRoutingDataSource routing = new AbstractRoutingDataSource() {
            @Override
            protected Object determineCurrentLookupKey() {
                return PoolContext.current();
            }
        };
        routing.setTargetDataSources(Map.of(
                PoolContext.Pool.API, apiPool,
                PoolContext.Pool.WORKER, workerPool));
        routing.setDefaultTargetDataSource(apiPool);
        routing.afterPropertiesSet();
        return routing;
    }

    private static HikariDataSource buildPool(String poolName, String url, String username, String password,
                                              String driver, int maxPoolSize, int minIdle, long connectionTimeoutMs,
                                              long maxLifetimeMs, String isolation, String initSql,
                                              MeterRegistry registry) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(poolName);
        config.setJdbcUrl(url);
        if (username != null) {
            config.setUsername(username);
        }
        if (password != null) {
            config.setPassword(password);
        }
        config.setDriverClassName(driver);
        config.setMaximumPoolSize(maxPoolSize);
        config.setMinimumIdle(minIdle);
        config.setConnectionTimeout(connectionTimeoutMs);
        config.setMaxLifetime(maxLifetimeMs);
        config.setTransactionIsolation(isolation);
        config.addDataSourceProperty("reWriteBatchedInserts", "true");
        if (initSql != null) {
            config.setConnectionInitSql(initSql);
        }
        if (registry != null) {
            config.setMetricRegistry(registry);
        }
        return new HikariDataSource(config);
    }

    @PreDestroy
    void closePools() {
        for (HikariDataSource pool : managedPools) {
            pool.close();
        }
    }
}
