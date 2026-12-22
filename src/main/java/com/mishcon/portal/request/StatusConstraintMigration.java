package com.mishcon.portal.request;

import java.util.Arrays;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Hibernate's ddl-auto=update creates a CHECK constraint listing the request statuses, but never
 * changes it afterwards. Without this, any request moving to a status added later (REVOKED) fails
 * on an existing database. Rewrites the constraint from the enum on start-up, in one statement.
 * Remove once the schema is managed by Flyway.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class StatusConstraintMigration implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(StatusConstraintMigration.class);
    static final String CONSTRAINT = "access_requests_status_check";

    private final JdbcTemplate jdbc;

    StatusConstraintMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static String sql() {
        String allowed = Arrays.stream(AccessRequest.Status.values())
                .map(s -> "'" + s.name() + "'")
                .collect(Collectors.joining(", "));
        return "ALTER TABLE access_requests DROP CONSTRAINT IF EXISTS " + CONSTRAINT
                + ", ADD CONSTRAINT " + CONSTRAINT + " CHECK (status IN (" + allowed + "))";
    }

    @Override
    public void run(ApplicationArguments args) {
        jdbc.execute(sql());
        log.info("Request status constraint allows {}", Arrays.toString(AccessRequest.Status.values()));
    }
}
