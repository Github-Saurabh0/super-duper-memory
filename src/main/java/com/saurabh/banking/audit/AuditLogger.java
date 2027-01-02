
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
    private static final long DEFAULT_INITIAL_RETRY_DELAY_MS = 500;
private static final long DEFAULT_MAX_RETRY_DELAY_MS = 4_000;
private static final double DEFAULT_BACKOFF_MULTIPLIER = 2.0;

    private final ConcurrentLinkedQueue<String> events = new ConcurrentLinkedQueue<>();
    private final AuditLoggerMetrics metrics =
        new AuditLoggerMetrics();

    private final ConnectionProvider connectionProvider;
    private final int maxRetries;
    private final long initialRetryDelayMs;
private final long maxRetryDelayMs;
private final double backoffMultiplier;

public AuditLogger() {
    this(
            DatabaseConnection::getConnection,
            DEFAULT_MAX_RETRIES,
            DEFAULT_INITIAL_RETRY_DELAY_MS,
            DEFAULT_MAX_RETRY_DELAY_MS,
            DEFAULT_BACKOFF_MULTIPLIER
    );
}

public AuditLogger(ConnectionProvider connectionProvider) {
    this(
            connectionProvider,
            DEFAULT_MAX_RETRIES,
            DEFAULT_INITIAL_RETRY_DELAY_MS,
            DEFAULT_MAX_RETRY_DELAY_MS,
            DEFAULT_BACKOFF_MULTIPLIER
    );
}

public AuditLogger(
        ConnectionProvider connectionProvider,
        int maxRetries) {

    this(
            connectionProvider,
            maxRetries,
            DEFAULT_INITIAL_RETRY_DELAY_MS,
            DEFAULT_MAX_RETRY_DELAY_MS,
            DEFAULT_BACKOFF_MULTIPLIER
    );
}

public AuditLogger(
        ConnectionProvider connectionProvider,
        int maxRetries,
        long initialRetryDelayMs,
        long maxRetryDelayMs,
        double backoffMultiplier) {

    if (connectionProvider == null) {
        throw new IllegalArgumentException(
                "Connection provider cannot be null");
    }

    if (maxRetries < 0) {
        throw new IllegalArgumentException(
                "Maximum retries cannot be negative");
    }

    if (initialRetryDelayMs < 0 || maxRetryDelayMs < 0) {
        throw new IllegalArgumentException(
                "Retry delays cannot be negative");
    }

    if (maxRetryDelayMs < initialRetryDelayMs) {
        throw new IllegalArgumentException(
                "Maximum retry delay cannot be less than initial retry delay");
    }

    if (!Double.isFinite(backoffMultiplier)
            || backoffMultiplier < 1.0) {
        throw new IllegalArgumentException(
                "Backoff multiplier must be finite and at least 1.0");
    }

    this.connectionProvider = connectionProvider;
    this.maxRetries = maxRetries;
    this.initialRetryDelayMs = initialRetryDelayMs;
    this.maxRetryDelayMs = maxRetryDelayMs;
    this.backoffMultiplier = backoffMultiplier;
}

    

    public void log(String event) {
    if (event == null || event.isBlank()) {
        throw new IllegalArgumentException(
                "Audit event cannot be empty");
    }

    LocalDateTime timestamp = LocalDateTime.now();
    String message = "[%s] %s".formatted(timestamp, event);

    events.add(message);
    metrics.recordEvent();

    System.out.println(message);

    persistEvent(message, timestamp);
}

    private void persistEvent(String message, LocalDateTime timestamp) {
    SQLException lastException = null;
    long retryDelayMs = initialRetryDelayMs;

    for (int attempt = 0; attempt <= maxRetries; attempt++) {

        if (attempt > 0) {
            metrics.recordRetryAttempt();
        }

        metrics.recordDatabaseAttempt();

        try (Connection connection = connectionProvider.getConnection();
             PreparedStatement statement = connection.prepareStatement(INSERT_SQL)) {

            statement.setString(1, message);
            statement.setTimestamp(2, Timestamp.valueOf(timestamp));
            statement.executeUpdate();

            metrics.recordSuccessfulEvent();
            return;

        } catch (SQLException e) {
            lastException = e;

            boolean transientFailure = isTransientFailure(e);

            if (transientFailure) {
                metrics.recordTransientFailure();
            } else {
                metrics.recordPermanentFailure();
            }

            if (!transientFailure || attempt == maxRetries) {
                break;
            }

            try {
                Thread.sleep(retryDelayMs);
            } catch (InterruptedException interruptedException) {
                Thread.currentThread().interrupt();
                metrics.recordFailedEvent();

                throw new IllegalStateException(
                        "Audit event persistence interrupted",
                        interruptedException
                );
            }

            retryDelayMs = calculateNextRetryDelay(retryDelayMs);
        }
    }

    metrics.recordFailedEvent();

    throw new IllegalStateException(
            "Failed to persist audit event",
            lastException
    );
}

long calculateNextRetryDelay(long currentDelayMs) {

    if (currentDelayMs >= maxRetryDelayMs) {
        return maxRetryDelayMs;
    }

    double nextDelay =
            currentDelayMs * backoffMultiplier;

    return (long) Math.min(
            nextDelay,
            maxRetryDelayMs);
}

    public List<String> getEvents() {
        return List.copyOf(events);
    }

    public AuditLoggerMetrics.Snapshot getMetrics() {
    return metrics.getSnapshot();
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
