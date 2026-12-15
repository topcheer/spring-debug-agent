package com.demo.cassandra;

import com.datastax.oss.driver.api.core.CqlIdentifier;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.CqlSessionBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.cassandra.CassandraProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Creates the configured keyspace before the application's {@link CqlSession} opens.
 *
 * <p>Spring Boot's auto-configured session is bound to {@code spring.cassandra.keyspace-name}; on a fresh
 * cluster that keyspace does not exist and the session cannot even start ({@code Invalid keyspace demo}),
 * so nothing in the application gets a chance to create it. This bean replaces Boot's: it opens a short
 * session without a keyspace, runs {@code CREATE KEYSPACE IF NOT EXISTS}, then opens the real session.
 * Without a configured keyspace it behaves exactly like Boot's bean.
 */
@Configuration
public class CassandraKeyspaceConfiguration {

    private static final Logger log = LoggerFactory.getLogger(CassandraKeyspaceConfiguration.class);

    @Bean(destroyMethod = "close")
    public CqlSession cqlSession(CqlSessionBuilder builder, CassandraProperties properties) {
        String keyspace = properties.getKeyspaceName();
        if (keyspace != null && !keyspace.isBlank()) {
            String name = CqlIdentifier.fromInternal(keyspace).asCql(false);
            try (CqlSession bootstrap = builder.withKeyspace((String) null).build()) {
                bootstrap.execute("CREATE KEYSPACE IF NOT EXISTS " + name
                        + " WITH replication = {'class': 'SimpleStrategy', 'replication_factor': 1}");
            }
            log.info("Cassandra keyspace {} present (created if the cluster did not have it)", name);
            builder.withKeyspace(keyspace);
        }
        return builder.build();
    }
}
