
package com.saurabh.banking.audit;

import com.saurabh.banking.database.ConnectionProvider;
import com.saurabh.banking.database.DatabaseConnection;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.concurrent.CopyOnWriteArrayList;

public class AuditLogger {

    private static final String INSERT_SQL = """
            INSERT INTO audit_logs (event_text, created_at)
            VALUES (?, ?)
            """;

    private final CopyOnWriteArrayList<String> events =
            new CopyOnWriteArrayList<>();

    private final ConnectionProvider connectionProvider;

    public AuditLogger() {
        this(DatabaseConnection::getConnection);
    }

    public AuditLogger(ConnectionProvider connectionProvider) {
        if (connectionProvider == null) {
            throw new IllegalArgumentException(
                    "Connection provider cannot be null"
            );
        }

        this.connectionProvider = connectionProvider;
    }

    public void log(String event) {
        if (event == null || event.isBlank()) {
            throw new IllegalArgumentException(
                    "Audit event cannot be empty"
            );
        }

        LocalDateTime timestamp = LocalDateTime.now();
        String message = "[%s] %s".formatted(timestamp, event);

        events.add(message);
        System.out.println(message);

        try (Connection connection =
                     connectionProvider.getConnection();
             PreparedStatement statement =
                     connection.prepareStatement(INSERT_SQL)) {

            statement.setString(1, message);
            statement.setTimestamp(
                    2, Timestamp.valueOf(timestamp)
            );

            statement.executeUpdate();

        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to persist audit event", e
            );
        }
    }

    public CopyOnWriteArrayList<String> getEvents() {
        return events;
    }
}
