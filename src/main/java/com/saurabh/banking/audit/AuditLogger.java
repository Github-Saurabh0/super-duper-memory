
package com.saurabh.banking.audit;

import com.saurabh.banking.database.ConnectionProvider;
import com.saurabh.banking.database.DatabaseConnection;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

public class AuditLogger {

    private static final String INSERT_SQL = """
            INSERT INTO audit_logs (event_text, created_at)
            VALUES (?, ?)
            """;

    private static final int DEFAULT_MAX_RETRIES = 3;

    private final ConcurrentLinkedQueue<String> events = new ConcurrentLinkedQueue<>();

    private final ConnectionProvider connectionProvider;
    private final int maxRetries;

    public AuditLogger() {
        this(DatabaseConnection::getConnection, DEFAULT_MAX_RETRIES);
    }

    public AuditLogger(ConnectionProvider connectionProvider) {
        this(connectionProvider, DEFAULT_MAX_RETRIES);
    }

    public AuditLogger(
            ConnectionProvider connectionProvider,
            int maxRetries) {

        if (connectionProvider == null) {
            throw new IllegalArgumentException(
                    "Connection provider cannot be null");
        }

        if (maxRetries < 0) {
            throw new IllegalArgumentException(
                    "Maximum retries cannot be negative");
        }

        this.connectionProvider = connectionProvider;
        this.maxRetries = maxRetries;
    }

    public void log(String event) {
        if (event == null || event.isBlank()) {
            throw new IllegalArgumentException(
                    "Audit event cannot be empty");
        }

        LocalDateTime timestamp = LocalDateTime.now();
        String message = "[%s] %s".formatted(timestamp, event);

        events.add(message);
        System.out.println(message);

        persistEvent(message, timestamp);
    }

    private void persistEvent(
        String message,
        LocalDateTime timestamp) {

    SQLException lastException = null;

    for (int attempt = 0; attempt <= maxRetries; attempt++) {
        try (Connection connection = connectionProvider.getConnection();
                PreparedStatement statement =
                        connection.prepareStatement(INSERT_SQL)) {

            statement.setString(1, message);
            statement.setTimestamp(
                    2, Timestamp.valueOf(timestamp));

            statement.executeUpdate();
            return;

        } catch (SQLException e) {
            lastException = e;

            if (!isTransientFailure(e)) {
                break;
            }
        }
    }

    throw new IllegalStateException(
            "Failed to persist audit event",
            lastException);
}

    public List<String> getEvents() {
        return List.copyOf(events);
    }

    private boolean isTransientFailure(SQLException exception) {
        String sqlState = exception.getSQLState();

        if (sqlState == null || sqlState.length() < 2) {
            return false;
        }

        String errorClass = sqlState.substring(0, 2);

        return switch (errorClass) {
            case "08", // Connection exception
                    "40", // Transaction rollback
                    "53", // Insufficient resources
                    "54", // Program limit exceeded
                    "57", // Operator intervention
                    "58" // System error
                -> true;
            default -> false;
        };
    }
}
