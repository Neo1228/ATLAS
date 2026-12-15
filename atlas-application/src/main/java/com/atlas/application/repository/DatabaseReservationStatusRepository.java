package com.atlas.application.repository;

import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.service.ReservationStatusReader;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** status polling 전용 read pool. JdbcTemplate bean을 노출하지 않아 primary auto-config를 바꾸지 않는다. */
@Component
@ConditionalOnProperty(name = "atlas.order-inventory-reservation.enabled", havingValue = "true")
public class DatabaseReservationStatusRepository implements ReservationStatusReader, DisposableBean {
    private final HikariDataSource dataSource;
    private final JdbcTemplate jdbc;

    public DatabaseReservationStatusRepository(
            @Value("${spring.datasource.url}") String url,
            @Value("${spring.datasource.username}") String username,
            @Value("${spring.datasource.password}") String password,
            @Value("${atlas.order-inventory-reservation.status-read.max-pool-size:5}") int maxPoolSize,
            @Value("${atlas.order-inventory-reservation.status-read.connection-timeout:1s}") Duration connectionTimeout) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("reservation-status-read");
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(maxPoolSize);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(connectionTimeout.toMillis());
        config.setValidationTimeout(Math.max(250, Math.min(500, connectionTimeout.toMillis() / 2)));
        config.setReadOnly(true);
        this.dataSource = new HikariDataSource(config);
        this.jdbc = new JdbcTemplate(dataSource);
    }

    @Override
    public Status find(UUID workflowId) {
        return jdbc.query("""
                SELECT workflow_id, workflow_state, updated_at, last_error_code
                FROM order_inventory_reservation_workflow WHERE workflow_id = ?
                """, resultSet -> resultSet.next() ? map(resultSet) : null, workflowId);
    }

    @Override
    public List<Status> findAll(List<UUID> workflowIds) {
        if (workflowIds.isEmpty()) return List.of();
        String placeholders = String.join(",", Collections.nCopies(workflowIds.size(), "?"));
        return jdbc.query("""
                SELECT workflow_id, workflow_state, updated_at, last_error_code
                FROM order_inventory_reservation_workflow
                WHERE workflow_id IN (%s)
                """.formatted(placeholders),
                (resultSet, rowNum) -> map(resultSet), workflowIds.toArray());
    }

    private static Status map(ResultSet resultSet) throws SQLException {
        return new Status(
                resultSet.getObject("workflow_id", UUID.class),
                LocationReservationWorkflowState.valueOf(resultSet.getString("workflow_state")),
                resultSet.getTimestamp("updated_at").toInstant(),
                resultSet.getString("last_error_code"));
    }

    @Override
    public void destroy() {
        dataSource.close();
    }
}
