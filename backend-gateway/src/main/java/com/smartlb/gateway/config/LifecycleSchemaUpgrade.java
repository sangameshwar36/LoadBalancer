package com.smartlb.gateway.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Pattern;

/**
 * One-off upgrade for databases created before the DRAINING / PAUSED server states. Hibernate pinned the enum's
 * values into the schema when it created {@code backend_servers.status}, and {@code ddl-auto=update} never
 * revisits them, so pausing a server would fail with "value not permitted" there:
 * <ul>
 *   <li>H2 (default dev profile): the column is an {@code ENUM(...)} type: converted to {@code VARCHAR(20)};</li>
 *   <li>PostgreSQL: a {@code CHECK (status in (...))} constraint without {@code PAUSED}: dropped.</li>
 * </ul>
 * A no-op on databases that already accept every status. Never blocks startup.
 */
@Slf4j
@Component
@Order(0)
public class LifecycleSchemaUpgrade implements ApplicationRunner {

    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9_]+");

    private final JdbcTemplate jdbc;

    public LifecycleSchemaUpgrade(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<String> types = jdbc.queryForList("""
                    select data_type from information_schema.columns
                    where lower(table_name) = 'backend_servers' and lower(column_name) = 'status'
                    """, String.class);
            if (types.stream().anyMatch(t -> t != null && t.equalsIgnoreCase("ENUM"))) {
                jdbc.execute("alter table backend_servers alter column status set data type varchar(20)");
                log.info("Converted backend_servers.status from ENUM to VARCHAR(20) (DRAINING/PAUSED support)");
            }
        } catch (RuntimeException e) {
            log.warn("Could not check the backend_servers.status column type: {}", e.toString());
        }
        try {
            List<String> stale = jdbc.queryForList("""
                    select tc.constraint_name from information_schema.table_constraints tc
                    join information_schema.check_constraints cc
                      on cc.constraint_name = tc.constraint_name and cc.constraint_schema = tc.constraint_schema
                    where lower(tc.table_name) = 'backend_servers' and tc.constraint_type = 'CHECK'
                      and upper(cc.check_clause) like '%CIRCUIT_OPEN%' and upper(cc.check_clause) not like '%PAUSED%'
                    """, String.class);
            for (String name : stale) {
                if (!SAFE_NAME.matcher(name).matches()) {
                    continue;
                }
                jdbc.execute("alter table backend_servers drop constraint " + name);
                log.info("Dropped stale server status constraint {} (DRAINING/PAUSED support)", name);
            }
        } catch (RuntimeException e) {
            log.warn("Could not check backend_servers status constraints: {}", e.toString());
        }
    }
}
