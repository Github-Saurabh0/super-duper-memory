
package com.saurabh.banking.audit;

import java.util.concurrent.atomic.LongAdder;

public class AuditLoggerMetrics {

    private final LongAdder totalEvents = new LongAdder();
    private final LongAdder totalDatabaseAttempts = new LongAdder();
    private final LongAdder successfulEvents = new LongAdder();
    private final LongAdder failedEvents = new LongAdder();
    private final LongAdder retryAttempts = new LongAdder();
    private final LongAdder transientFailures = new LongAdder();
    private final LongAdder permanentFailures = new LongAdder();

    void recordEvent() {
        totalEvents.increment();
    }

    void recordDatabaseAttempt() {
        totalDatabaseAttempts.increment();
    }

    void recordSuccessfulEvent() {
        successfulEvents.increment();
    }

    void recordFailedEvent() {
        failedEvents.increment();
    }

    void recordRetryAttempt() {
        retryAttempts.increment();
    }

    void recordTransientFailure() {
        transientFailures.increment();
    }

    void recordPermanentFailure() {
        permanentFailures.increment();
    }

    public Snapshot getSnapshot() {
        return new Snapshot(
                totalEvents.sum(),
                totalDatabaseAttempts.sum(),
                successfulEvents.sum(),
                failedEvents.sum(),
                retryAttempts.sum(),
                transientFailures.sum(),
                permanentFailures.sum()
        );
    }

    public record Snapshot(
            long totalEvents,
            long totalDatabaseAttempts,
            long successfulEvents,
            long failedEvents,
            long retryAttempts,
            long transientFailures,
            long permanentFailures
    ) {}
}
