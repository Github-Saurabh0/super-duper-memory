
package com.saurabh.banking.audit;

import com.saurabh.banking.database.ConnectionProvider;
import com.saurabh.banking.database.DatabaseConnection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicReference;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import java.lang.reflect.Proxy;
import java.sql.Timestamp;
import java.time.LocalDateTime;

class AuditLoggerTest {

    private AuditLogger auditLogger;

    @BeforeEach
    void setUp() {
        auditLogger = new AuditLogger();
    }

    @Test
    void shouldStoreEventInMemoryAndDatabase() throws SQLException {
        String event = "DAY7_TEST_" + System.nanoTime();

        auditLogger.log(event);

        assertEquals(1, auditLogger.getEvents().size());
        assertTrue(auditLogger.getEvents().get(0).contains(event));

        String sql = """
                SELECT COUNT(*)
                FROM audit_logs
                WHERE event_text LIKE ?
                """;

        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, "%" + event + "%");

            try (ResultSet resultSet = statement.executeQuery()) {
                assertTrue(resultSet.next());
                assertEquals(1, resultSet.getInt(1));
            }
        } finally {
            deleteTestEvent(event);
        }
    }

    @Test
    void shouldRejectNullEvent() {
        assertThrows(
                IllegalArgumentException.class,
                () -> auditLogger.log(null));
    }

    @Test
    void shouldRejectBlankEvent() {
        assertThrows(
                IllegalArgumentException.class,
                () -> auditLogger.log(" "));
    }

    private void deleteTestEvent(String event) throws SQLException {
        String sql = """
                DELETE FROM audit_logs
                WHERE event_text LIKE ?
                """;

        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, "%" + event + "%");
            statement.executeUpdate();
        }
    }

    @Test
    void shouldRetainEventInMemoryWhenDatabasePersistenceFails() {

        SQLException databaseFailure = new SQLException("Simulated database connection failure");

        AuditLogger logger = new AuditLogger(() -> {
            throw databaseFailure;
        }, 0);

        String event = "DAY64_DATABASE_FAILURE_TEST";

        IllegalStateException thrown = assertThrows(
                IllegalStateException.class,
                () -> logger.log(event));

        assertEquals(
                "Failed to persist audit event",
                thrown.getMessage());

        assertSame(databaseFailure, thrown.getCause());

        assertEquals(1, logger.getEvents().size());

        assertTrue(
                logger.getEvents().get(0).contains(event));
    }

    @Test
    void shouldPreventExternalModificationOfAuditEvents() {

        AuditLogger logger = new AuditLogger(() -> {
            throw new SQLException("Simulated database failure");
        });

        assertThrows(
                IllegalStateException.class,
                () -> logger.log("DAY65_TEST_EVENT"));

        List<String> events = logger.getEvents();

        assertThrows(
                UnsupportedOperationException.class,
                () -> events.add("UNAUTHORIZED_EVENT"));

        assertThrows(
                UnsupportedOperationException.class,
                () -> events.remove(0));

        assertEquals(1, logger.getEvents().size());
        assertTrue(logger.getEvents().get(0).contains("DAY65_TEST_EVENT"));
    }

    @Test
    void shouldReturnIndependentSnapshotOfAuditEvents() {

        AuditLogger logger = new AuditLogger(() -> {
            throw new SQLException("Simulated database failure");
        });

        assertThrows(
                IllegalStateException.class,
                () -> logger.log("DAY65_FIRST_EVENT"));

        List<String> firstSnapshot = logger.getEvents();

        assertThrows(
                IllegalStateException.class,
                () -> logger.log("DAY65_SECOND_EVENT"));

        assertEquals(1, firstSnapshot.size());
        assertEquals(2, logger.getEvents().size());
    }

    @Test
    void shouldHandleConcurrentEventLoggingWithoutLosingOrDuplicatingEvents()
            throws Exception {

        int threadCount = 10;
        int eventsPerThread = 20;
        int expectedEvents = threadCount * eventsPerThread;

        AuditLogger logger = new AuditLogger(() -> {
            throw new SQLException("Simulated database failure");
        });

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new java.util.ArrayList<>();

            for (int thread = 0; thread < threadCount; thread++) {

                final int threadId = thread;

                futures.add(executor.submit(() -> {
                    ready.countDown();

                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(
                                "Concurrent test start timed out");
                    }

                    for (int i = 0; i < eventsPerThread; i++) {

                        String event = "DAY66_THREAD_" + threadId + "_EVENT_" + i;

                        assertThrows(
                                IllegalStateException.class,
                                () -> logger.log(event));
                    }

                    return null;
                }));
            }

            assertTrue(
                    ready.await(5, TimeUnit.SECONDS),
                    "All threads should be ready");

            start.countDown();

            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }

        } finally {
            start.countDown();
            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Executor should terminate");
        }

        List<String> events = logger.getEvents();

        assertEquals(expectedEvents, events.size());

        Set<String> uniqueEvents = new HashSet<>(events);

        assertEquals(
                expectedEvents,
                uniqueEvents.size(),
                "No duplicate events should exist");
    }

    @Test
    void shouldProvideSafeSnapshotsDuringConcurrentLogging()
            throws Exception {

        int writerCount = 5;
        int readerCount = 3;
        int eventsPerWriter = 20;

        AuditLogger logger = new AuditLogger(() -> {
            throw new SQLException("Simulated database failure");
        });

        ExecutorService executor = Executors.newFixedThreadPool(writerCount + readerCount);

        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch writersDone = new CountDownLatch(writerCount);

        try {
            List<Future<?>> futures = new java.util.ArrayList<>();

            // Writer tasks
            for (int writer = 0; writer < writerCount; writer++) {
                final int writerId = writer;

                futures.add(executor.submit(() -> {
                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "Writer start timed out");
                        }

                        for (int i = 0; i < eventsPerWriter; i++) {
                            String event = "DAY66_WRITER_" + writerId + "_EVENT_" + i;

                            assertThrows(
                                    IllegalStateException.class,
                                    () -> logger.log(event));
                        }

                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Writer thread interrupted", e);

                    } finally {
                        writersDone.countDown();
                    }
                }));
            }

            // Reader tasks
            for (int reader = 0; reader < readerCount; reader++) {
                futures.add(executor.submit(() -> {
                    try {
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Reader thread interrupted", e);
                    }

                    int previousSize = 0;

                    do {
                        List<String> snapshot = logger.getEvents();

                        assertTrue(snapshot.size() >= previousSize);
                        assertEquals(
                                snapshot.size(),
                                new HashSet<>(snapshot).size());

                        assertThrows(
                                UnsupportedOperationException.class,
                                () -> snapshot.add("UNAUTHORIZED_EVENT"));

                        previousSize = snapshot.size();

                    } while (writersDone.getCount() > 0);
                }));
            }

            start.countDown();

            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }

        } finally {
            start.countDown();
            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS));
        }

        assertEquals(
                writerCount * eventsPerWriter,
                logger.getEvents().size());
    }

    @Test
    void shouldIsolateDatabaseFailuresAcrossConcurrentThreads()
            throws Exception {

        int threadCount = 10;
        int eventsPerThread = 10;
        int expectedEvents = threadCount * eventsPerThread;

        AtomicInteger connectionAttempts = new AtomicInteger();

        ConcurrentHashMap<String, SQLException> failures = new ConcurrentHashMap<>();

        AuditLogger logger = new AuditLogger(() -> {
            connectionAttempts.incrementAndGet();

            throw new SQLException("Simulated concurrent database failure");
        }, 0);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new java.util.ArrayList<>();

            for (int thread = 0; thread < threadCount; thread++) {

                final int threadId = thread;

                futures.add(executor.submit(() -> {
                    ready.countDown();

                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "Concurrent start timed out");
                        }

                        for (int i = 0; i < eventsPerThread; i++) {

                            String event = "DAY67_THREAD_" + threadId + "_EVENT_" + i;

                            IllegalStateException thrown = assertThrows(
                                    IllegalStateException.class,
                                    () -> logger.log(event));

                            assertInstanceOf(
                                    SQLException.class,
                                    thrown.getCause());

                            assertEquals(
                                    "Simulated concurrent database failure",
                                    thrown.getCause().getMessage());

                            failures.put(
                                    event,
                                    (SQLException) thrown.getCause());
                        }

                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(
                                "Thread interrupted", e);
                    }

                    return null;
                }));
            }

            assertTrue(
                    ready.await(5, TimeUnit.SECONDS),
                    "All threads should be ready");

            start.countDown();

            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }

        } finally {
            start.countDown();
            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Executor should terminate");
        }

        List<String> events = logger.getEvents();

        assertEquals(expectedEvents, events.size());
        assertEquals(expectedEvents, connectionAttempts.get());
        assertEquals(expectedEvents, failures.size());

        assertEquals(
                expectedEvents,
                new HashSet<>(events).size(),
                "No event should be lost or duplicated");

        assertEquals(
                expectedEvents,
                new HashSet<>(failures.values()).size(),
                "Each failed attempt should retain its own SQLException");
    }

    @Test
    void shouldPreserveEventOrderWithinEachThreadDuringConcurrentLogging()
            throws Exception {

        int threadCount = 10;
        int eventsPerThread = 20;
        int expectedEvents = threadCount * eventsPerThread;

        AuditLogger logger = new AuditLogger(() -> {
            throw new SQLException("Simulated database failure");
        });

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new java.util.ArrayList<>();

            for (int thread = 0; thread < threadCount; thread++) {
                final int threadId = thread;

                futures.add(executor.submit(() -> {
                    ready.countDown();

                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "Concurrent start timed out");
                        }

                        for (int i = 0; i < eventsPerThread; i++) {
                            String event = "DAY68_THREAD_" + threadId + "_EVENT_" + i;

                            assertThrows(
                                    IllegalStateException.class,
                                    () -> logger.log(event));
                        }

                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(
                                "Thread interrupted", e);
                    }

                    return null;
                }));
            }

            assertTrue(
                    ready.await(5, TimeUnit.SECONDS),
                    "All threads should be ready");

            start.countDown();

            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }

        } finally {
            start.countDown();
            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Executor should terminate");
        }

        List<String> events = logger.getEvents();

        assertEquals(expectedEvents, events.size());

        assertEquals(
                expectedEvents,
                new HashSet<>(events).size(),
                "No event should be duplicated");

        for (int threadId = 0; threadId < threadCount; threadId++) {
            int previousPosition = -1;

            for (int eventId = 0; eventId < eventsPerThread; eventId++) {
                String expectedEvent = "DAY68_THREAD_" + threadId + "_EVENT_" + eventId;

                int currentPosition = -1;

                for (int position = 0; position < events.size(); position++) {
                    if (events.get(position).contains(expectedEvent)) {
                        currentPosition = position;
                        break;
                    }
                }

                assertTrue(
                        currentPosition > previousPosition,
                        "Event order was not preserved for thread "
                                + threadId + ", event " + eventId);

                previousPosition = currentPosition;
            }
        }
    }

    @Test
    void shouldRejectInvalidEventsWithoutAffectingConcurrentValidEvents()
            throws Exception {

        int threadCount = 10;
        int eventsPerThread = 10;
        int expectedEvents = threadCount * eventsPerThread;

        AtomicInteger connectionAttempts = new AtomicInteger();

        AuditLogger logger = new AuditLogger(() -> {
            connectionAttempts.incrementAndGet();
            throw new SQLException("Simulated database failure");
        }, 0);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new java.util.ArrayList<>();

            for (int thread = 0; thread < threadCount; thread++) {
                final int threadId = thread;

                futures.add(executor.submit(() -> {
                    ready.countDown();

                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "Concurrent start timed out");
                        }

                        for (int i = 0; i < eventsPerThread; i++) {
                            assertThrows(
                                    IllegalArgumentException.class,
                                    () -> logger.log(null));

                            assertThrows(
                                    IllegalArgumentException.class,
                                    () -> logger.log("   "));

                            String event = "DAY69_THREAD_" + threadId + "_EVENT_" + i;

                            assertThrows(
                                    IllegalStateException.class,
                                    () -> logger.log(event));
                        }

                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(
                                "Thread interrupted", e);
                    }

                    return null;
                }));
            }

            assertTrue(
                    ready.await(5, TimeUnit.SECONDS),
                    "All threads should be ready");

            start.countDown();

            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }

        } finally {
            start.countDown();
            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Executor should terminate");
        }

        List<String> events = logger.getEvents();

        assertEquals(expectedEvents, events.size());

        assertEquals(
                expectedEvents,
                connectionAttempts.get(),
                "Invalid events must not trigger database connections");

        assertEquals(
                expectedEvents,
                new HashSet<>(events).size(),
                "Valid events should not be duplicated");

        for (int threadId = 0; threadId < threadCount; threadId++) {
            for (int eventId = 0; eventId < eventsPerThread; eventId++) {
                String expectedEvent = "DAY69_THREAD_" + threadId + "_EVENT_" + eventId;

                assertTrue(
                        events.stream().anyMatch(
                                event -> event.contains(expectedEvent)),
                        "Missing valid event: " + expectedEvent);
            }
        }
    }

    @Test
    void shouldKeepExistingSnapshotIsolatedDuringConcurrentLogging()
            throws Exception {

        int threadCount = 10;
        int eventsPerThread = 10;
        int expectedNewEvents = threadCount * eventsPerThread;

        AuditLogger logger = new AuditLogger(() -> {
            throw new SQLException("Simulated database failure");
        });

        assertThrows(
                IllegalStateException.class,
                () -> logger.log("DAY70_INITIAL_EVENT"));

        List<String> originalSnapshot = logger.getEvents();

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new java.util.ArrayList<>();

            for (int thread = 0; thread < threadCount; thread++) {
                final int threadId = thread;

                futures.add(executor.submit(() -> {
                    ready.countDown();

                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "Concurrent start timed out");
                        }

                        for (int i = 0; i < eventsPerThread; i++) {
                            String event = "DAY70_THREAD_" + threadId + "_EVENT_" + i;

                            assertThrows(
                                    IllegalStateException.class,
                                    () -> logger.log(event));
                        }

                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(
                                "Thread interrupted", e);
                    }

                    return null;
                }));
            }

            assertTrue(
                    ready.await(5, TimeUnit.SECONDS),
                    "All threads should be ready");

            start.countDown();

            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }

        } finally {
            start.countDown();
            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Executor should terminate");
        }

        List<String> latestSnapshot = logger.getEvents();

        assertEquals(
                1,
                originalSnapshot.size(),
                "Original snapshot should retain its initial size");

        assertTrue(
                originalSnapshot.get(0).contains("DAY70_INITIAL_EVENT"),
                "Original snapshot should retain its initial event");

        assertEquals(
                expectedNewEvents + 1,
                latestSnapshot.size(),
                "Latest snapshot should contain all logged events");

        assertEquals(
                expectedNewEvents + 1,
                new HashSet<>(latestSnapshot).size(),
                "No event should be duplicated");

        assertFalse(
                originalSnapshot == latestSnapshot,
                "Each snapshot should be an independent list");
    }

    @Test
    void shouldRetainAllEventsDuringHighVolumeConcurrentLogging()
            throws Exception {

        int threadCount = 20;
        int eventsPerThread = 50;
        int expectedEvents = threadCount * eventsPerThread;

        AtomicInteger connectionAttempts = new AtomicInteger();

        AuditLogger logger = new AuditLogger(() -> {
            connectionAttempts.incrementAndGet();
            throw new SQLException("Simulated database failure");
        }, 0);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new java.util.ArrayList<>();

            for (int thread = 0; thread < threadCount; thread++) {
                final int threadId = thread;

                futures.add(executor.submit(() -> {
                    ready.countDown();

                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "Concurrent start timed out");
                        }

                        for (int i = 0; i < eventsPerThread; i++) {
                            String event = "DAY71_THREAD_" + threadId + "_EVENT_" + i;

                            assertThrows(
                                    IllegalStateException.class,
                                    () -> logger.log(event));
                        }

                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(
                                "Thread interrupted", e);
                    }

                    return null;
                }));
            }

            assertTrue(
                    ready.await(10, TimeUnit.SECONDS),
                    "All threads should be ready");

            start.countDown();

            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }

        } finally {
            start.countDown();
            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(10, TimeUnit.SECONDS),
                    "Executor should terminate");
        }

        List<String> events = logger.getEvents();

        assertEquals(
                expectedEvents,
                events.size(),
                "All 1000 events should be retained");

        assertEquals(
                expectedEvents,
                connectionAttempts.get(),
                "Every valid event should attempt database persistence");

        assertEquals(
                expectedEvents,
                new HashSet<>(events).size(),
                "No event should be duplicated");

        for (int threadId = 0; threadId < threadCount; threadId++) {
            for (int eventId = 0; eventId < eventsPerThread; eventId++) {
                String expectedEvent = "DAY71_THREAD_" + threadId + "_EVENT_" + eventId;

                assertTrue(
                        events.stream().anyMatch(
                                event -> event.contains(expectedEvent)),
                        "Missing event: " + expectedEvent);
            }
        }
    }

    @Test
    void shouldMeasureConcurrentAuditLoggingThroughput()
            throws Exception {

        int threadCount = 20;
        int eventsPerThread = 50;
        int expectedEvents = threadCount * eventsPerThread;

        AuditLogger logger = new AuditLogger(() -> {
            throw new SQLException("Simulated database failure");
        });

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);

        long startTime;
        long endTime;

        try {
            List<Future<?>> futures = new java.util.ArrayList<>();

            for (int thread = 0; thread < threadCount; thread++) {
                final int threadId = thread;

                futures.add(executor.submit(() -> {
                    ready.countDown();

                    try {
                        if (!start.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "Concurrent start timed out");
                        }

                        for (int i = 0; i < eventsPerThread; i++) {
                            String event = "DAY72_THREAD_" + threadId + "_EVENT_" + i;

                            assertThrows(
                                    IllegalStateException.class,
                                    () -> logger.log(event));
                        }

                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(
                                "Thread interrupted", e);
                    }

                    return null;
                }));
            }

            assertTrue(
                    ready.await(10, TimeUnit.SECONDS),
                    "All threads should be ready");

            startTime = System.nanoTime();
            start.countDown();

            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }

            endTime = System.nanoTime();

        } finally {
            start.countDown();
            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(10, TimeUnit.SECONDS),
                    "Executor should terminate");
        }

        List<String> events = logger.getEvents();

        long durationNanos = endTime - startTime;
        double durationMillis = durationNanos / 1_000_000.0;
        double eventsPerSecond = expectedEvents / (durationNanos / 1_000_000_000.0);

        assertEquals(
                expectedEvents,
                events.size(),
                "All events should be retained");

        assertEquals(
                expectedEvents,
                new HashSet<>(events).size(),
                "No duplicate events should exist");

        System.err.printf(
                "%nDAY73 PERFORMANCE BENCHMARK%n" +
                        "Threads: %d%n" +
                        "Total events: %d%n" +
                        "Duration: %.2f ms%n" +
                        "Throughput: %.2f events/second%n",
                threadCount,
                expectedEvents,
                durationMillis,
                eventsPerSecond);
    }

    @Test
    void shouldKeepSnapshotImmutableDuringConcurrentLogging() {
        AuditLogger logger = new AuditLogger(
                () -> {
                    throw new SQLException("Simulated database failure");
                });

        try {
            logger.log("INITIAL_EVENT");
        } catch (IllegalStateException expected) {
            // Database failure is expected.
        }

        List<String> snapshot = logger.getEvents();

        ExecutorService executor = Executors.newFixedThreadPool(10);

        try {
            List<Future<?>> futures = new ArrayList<>();

            for (int i = 0; i < 10; i++) {
                final int threadId = i;

                futures.add(executor.submit(() -> {
                    for (int j = 0; j < 20; j++) {
                        try {
                            logger.log(
                                    "THREAD_" + threadId + "_EVENT_" + j);
                        } catch (IllegalStateException expected) {
                            // Database failure is expected.
                        }
                    }
                }));
            }

            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }

            assertEquals(1, snapshot.size());
            assertTrue(snapshot.get(0).contains("INITIAL_EVENT"));

            assertThrows(
                    UnsupportedOperationException.class,
                    () -> snapshot.add("EXTERNAL_EVENT"));

            assertEquals(201, logger.getEvents().size());

        } catch (Exception e) {
            throw new AssertionError(
                    "Concurrent snapshot test failed", e);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldMaintainSnapshotIsolationAcrossMultipleConcurrentReaders() {
        AuditLogger logger = new AuditLogger(
                () -> {
                    throw new SQLException("Simulated database failure");
                });

        ExecutorService executor = Executors.newFixedThreadPool(8);

        try {
            List<Future<?>> writers = new ArrayList<>();

            for (int i = 0; i < 4; i++) {
                final int writerId = i;

                writers.add(executor.submit(() -> {
                    for (int j = 0; j < 25; j++) {
                        try {
                            logger.log("WRITER_" + writerId + "_EVENT_" + j);
                        } catch (IllegalStateException expected) {
                            // Database failure is expected.
                        }
                    }
                }));
            }

            List<Future<?>> readers = new ArrayList<>();

            for (int i = 0; i < 4; i++) {
                readers.add(executor.submit(() -> {
                    for (int j = 0; j < 25; j++) {
                        List<String> snapshot = logger.getEvents();

                        assertNotNull(snapshot);
                        assertEquals(
                                snapshot.size(),
                                new HashSet<>(snapshot).size());

                        assertThrows(
                                UnsupportedOperationException.class,
                                () -> snapshot.add("INVALID_EVENT"));
                    }
                }));
            }

            for (Future<?> future : writers) {
                future.get(15, TimeUnit.SECONDS);
            }

            for (Future<?> future : readers) {
                future.get(15, TimeUnit.SECONDS);
            }

            List<String> finalSnapshot = logger.getEvents();

            assertEquals(100, finalSnapshot.size());
            assertEquals(
                    100,
                    new HashSet<>(finalSnapshot).size());

        } catch (Exception e) {
            throw new AssertionError(
                    "Concurrent reader snapshot test failed", e);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldPreserveEventOrderingForEachThreadDuringConcurrentLogging() {
        int threadCount = 10;
        int eventsPerThread = 50;
        int totalEvents = threadCount * eventsPerThread;

        AuditLogger logger = new AuditLogger(
                () -> {
                    throw new SQLException("Simulated database failure");
                });

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new ArrayList<>();

            for (int i = 0; i < threadCount; i++) {
                final int threadId = i;

                futures.add(executor.submit(() -> {
                    try {
                        startLatch.await();

                        for (int j = 0; j < eventsPerThread; j++) {
                            try {
                                logger.log(
                                        "THREAD_" + threadId + "_EVENT_" + j);
                            } catch (IllegalStateException expected) {
                                // Database failure is expected.
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }));
            }

            startLatch.countDown();

            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }

            List<String> events = logger.getEvents();

            assertEquals(totalEvents, events.size());

            assertEquals(
                    totalEvents,
                    new HashSet<>(events).size(),
                    "Duplicate events should not exist");

            for (int threadId = 0; threadId < threadCount; threadId++) {
                int previousIndex = -1;

                for (int eventNumber = 0; eventNumber < eventsPerThread; eventNumber++) {

                    String expectedEvent = "THREAD_" + threadId + "_EVENT_" + eventNumber;

                    int currentIndex = -1;

                    for (int index = 0; index < events.size(); index++) {
                        if (events.get(index).contains(expectedEvent)) {
                            currentIndex = index;
                            break;
                        }
                    }

                    assertTrue(
                            currentIndex > previousIndex,
                            "Event order is incorrect for thread " + threadId);

                    previousIndex = currentIndex;
                }
            }

        } catch (Exception e) {
            throw new AssertionError(
                    "Concurrent event ordering test failed", e);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldMaintainDataIntegrityDuringHighVolumeConcurrentLogging() {
        int threadCount = 20;
        int eventsPerThread = 100;
        int totalEvents = threadCount * eventsPerThread;

        AuditLogger logger = new AuditLogger(
                () -> {
                    throw new SQLException("Simulated database failure");
                });

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new ArrayList<>();

            for (int i = 0; i < threadCount; i++) {
                final int threadId = i;

                futures.add(executor.submit(() -> {
                    try {
                        startLatch.await();

                        for (int j = 0; j < eventsPerThread; j++) {
                            try {
                                logger.log(
                                        "HIGH_VOLUME_THREAD_" + threadId
                                                + "_EVENT_" + j);
                            } catch (IllegalStateException expected) {
                                // Database failure is expected.
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }));
            }

            startLatch.countDown();

            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }

            List<String> events = logger.getEvents();

            assertEquals(totalEvents, events.size());

            Set<String> uniqueEvents = new HashSet<>(events);

            assertEquals(
                    totalEvents,
                    uniqueEvents.size(),
                    "Duplicate events detected");

            for (int threadId = 0; threadId < threadCount; threadId++) {
                for (int eventNumber = 0; eventNumber < eventsPerThread; eventNumber++) {

                    String expectedEvent = "HIGH_VOLUME_THREAD_" + threadId
                            + "_EVENT_" + eventNumber;

                    assertTrue(
                            events.stream().anyMatch(
                                    event -> event.contains(expectedEvent)),
                            "Missing event: " + expectedEvent);
                }
            }

        } catch (Exception e) {
            throw new AssertionError(
                    "High-volume concurrent logging test failed", e);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldRecoverDatabasePersistenceAfterConnectionFailure() {
        AtomicInteger connectionAttempts = new AtomicInteger();
        List<String> persistedEvents = new ArrayList<>();

        AuditLogger logger = new AuditLogger(() -> {
            int attempt = connectionAttempts.incrementAndGet();

            if (attempt == 1) {
                throw new SQLException("Simulated database connection failure", "08006");
            }

            return createMockConnection(persistedEvents);
        });

        assertDoesNotThrow(() -> logger.log("FIRST_EVENT"));

        assertEquals(2, connectionAttempts.get());
        assertEquals(1, logger.getEvents().size());
        assertTrue(logger.getEvents().get(0).contains("FIRST_EVENT"));
        assertEquals(1, persistedEvents.size());
        assertTrue(persistedEvents.get(0).contains("FIRST_EVENT"));

        assertDoesNotThrow(() -> logger.log("SECOND_EVENT"));

        assertEquals(3, connectionAttempts.get());
        assertEquals(2, logger.getEvents().size());
        assertEquals(2, persistedEvents.size());
        assertTrue(persistedEvents.get(1).contains("SECOND_EVENT"));
    }

    private Connection createMockConnection(List<String> persistedEvents) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        String[] eventMessage = new String[1];

                        return Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[] { PreparedStatement.class },
                                (statementProxy, statementMethod, statementArgs) -> {
                                    if ("setString".equals(statementMethod.getName())
                                            && (int) statementArgs[0] == 1) {
                                        eventMessage[0] = (String) statementArgs[1];
                                    } else if ("executeUpdate".equals(statementMethod.getName())) {
                                        persistedEvents.add(eventMessage[0]);
                                        return 1;
                                    }
                                    return null;
                                });
                    }
                    return null;
                });
    }

    @Test
    void shouldRetainEventAfterRetryExhaustionAndPersistSubsequentEvent() {
        AtomicInteger connectionAttempts = new AtomicInteger();
        List<String> persistedEvents = new ArrayList<>();

        AuditLogger logger = new AuditLogger(() -> {
            int attempt = connectionAttempts.incrementAndGet();

            if (attempt <= 4) {
                throw new SQLException("Simulated database failure", "08006");
            }

            return createMockConnection(persistedEvents);
        });

        IllegalStateException failure = assertThrows(
                IllegalStateException.class,
                () -> logger.log("FAILED_EVENT_AFTER_RETRY_EXHAUSTION"));

        assertEquals("Failed to persist audit event", failure.getMessage());
        assertEquals(4, connectionAttempts.get());
        assertEquals(0, persistedEvents.size());
        assertEquals(1, logger.getEvents().size());
        assertTrue(logger.getEvents().get(0).contains("FAILED_EVENT_AFTER_RETRY_EXHAUSTION"));

        assertDoesNotThrow(() -> logger.log("SUCCESSFUL_EVENT_AFTER_RECOVERY"));

        assertEquals(5, connectionAttempts.get());
        assertEquals(2, logger.getEvents().size());
        assertEquals(1, persistedEvents.size());
        assertTrue(persistedEvents.get(0).contains("SUCCESSFUL_EVENT_AFTER_RECOVERY"));
    }

    @Test
    void shouldCloseDatabaseResourcesWhenAuditPersistenceFails() {
        AtomicBoolean connectionClosed = new AtomicBoolean(false);
        AtomicBoolean statementClosed = new AtomicBoolean(false);

        Connection connection = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        return Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[] { PreparedStatement.class },
                                (statementProxy, statementMethod, statementArgs) -> {
                                    if ("executeUpdate".equals(statementMethod.getName())) {
                                        throw new SQLException("Simulated insert failure");
                                    }

                                    if ("close".equals(statementMethod.getName())) {
                                        statementClosed.set(true);
                                        return null;
                                    }

                                    return null;
                                });
                    }

                    if ("close".equals(method.getName())) {
                        connectionClosed.set(true);
                        return null;
                    }

                    return null;
                });

        AuditLogger logger = new AuditLogger(() -> connection, 0);

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> logger.log("RESOURCE_CLEANUP_FAILURE_EVENT"));

        assertEquals("Failed to persist audit event", exception.getMessage());
        assertTrue(exception.getCause() instanceof SQLException);

        assertTrue(statementClosed.get(),
                "PreparedStatement should be closed after persistence failure");

        assertTrue(connectionClosed.get(),
                "Connection should be closed after persistence failure");

        assertEquals(1, logger.getEvents().size());
        assertTrue(logger.getEvents().get(0)
                .contains("RESOURCE_CLEANUP_FAILURE_EVENT"));
    }

    @Test
    void shouldCloseConnectionWhenStatementCreationFails() {
        AtomicBoolean connectionClosed = new AtomicBoolean(false);

        Connection connection = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        throw new SQLException("Simulated statement creation failure");
                    }

                    if ("close".equals(method.getName())) {
                        connectionClosed.set(true);
                        return null;
                    }

                    return null;
                });

        AuditLogger logger = new AuditLogger(() -> connection, 0);

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> logger.log("STATEMENT_CREATION_FAILURE_EVENT"));

        assertEquals("Failed to persist audit event", exception.getMessage());
        assertTrue(exception.getCause() instanceof SQLException);

        assertTrue(
                connectionClosed.get(),
                "Connection should close when statement creation fails");

        assertEquals(1, logger.getEvents().size());
        assertTrue(
                logger.getEvents().get(0).contains("STATEMENT_CREATION_FAILURE_EVENT"));
    }

    @Test
    void shouldBindCorrectParametersWhenPersistingAuditEvent() {
        AtomicBoolean eventParameterBound = new AtomicBoolean(false);
        AtomicBoolean timestampParameterBound = new AtomicBoolean(false);
        AtomicBoolean insertExecuted = new AtomicBoolean(false);

        String[] capturedEvent = new String[1];
        Timestamp[] capturedTimestamp = new Timestamp[1];

        Connection connection = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        return Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[] { PreparedStatement.class },
                                (statementProxy, statementMethod, statementArgs) -> {

                                    if ("setString".equals(statementMethod.getName())) {
                                        assertEquals(1, statementArgs[0]);
                                        capturedEvent[0] = (String) statementArgs[1];
                                        eventParameterBound.set(true);
                                        return null;
                                    }

                                    if ("setTimestamp".equals(statementMethod.getName())) {
                                        assertEquals(2, statementArgs[0]);
                                        capturedTimestamp[0] = (Timestamp) statementArgs[1];
                                        timestampParameterBound.set(true);
                                        return null;
                                    }

                                    if ("executeUpdate".equals(statementMethod.getName())) {
                                        insertExecuted.set(true);
                                        return 1;
                                    }

                                    return null;
                                });
                    }

                    return null;
                });

        AuditLogger logger = new AuditLogger(() -> connection);

        logger.log("PARAMETER_BINDING_TEST");

        assertTrue(eventParameterBound.get());
        assertTrue(timestampParameterBound.get());
        assertTrue(insertExecuted.get());

        assertNotNull(capturedEvent[0]);
        assertTrue(capturedEvent[0].contains("PARAMETER_BINDING_TEST"));

        assertNotNull(capturedTimestamp[0]);
        assertEquals(capturedEvent[0], logger.getEvents().get(0));
    }

    @Test
    void shouldPreserveBoundParametersWhenInsertExecutionFails() {
        AtomicBoolean eventParameterBound = new AtomicBoolean(false);
        AtomicBoolean timestampParameterBound = new AtomicBoolean(false);

        String[] capturedEvent = new String[1];
        Timestamp[] capturedTimestamp = new Timestamp[1];

        Connection connection = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        return Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[] { PreparedStatement.class },
                                (statementProxy, statementMethod, statementArgs) -> {

                                    if ("setString".equals(statementMethod.getName())) {
                                        assertEquals(1, statementArgs[0]);
                                        capturedEvent[0] = (String) statementArgs[1];
                                        eventParameterBound.set(true);
                                        return null;
                                    }

                                    if ("setTimestamp".equals(statementMethod.getName())) {
                                        assertEquals(2, statementArgs[0]);
                                        capturedTimestamp[0] = (Timestamp) statementArgs[1];
                                        timestampParameterBound.set(true);
                                        return null;
                                    }

                                    if ("executeUpdate".equals(statementMethod.getName())) {
                                        throw new SQLException("Simulated insert execution failure");
                                    }

                                    return null;
                                });
                    }

                    return null;
                });

        AuditLogger logger = new AuditLogger(() -> connection, 0);

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> logger.log("INSERT_EXECUTION_FAILURE_EVENT"));

        assertEquals("Failed to persist audit event", exception.getMessage());
        assertTrue(exception.getCause() instanceof SQLException);

        assertTrue(eventParameterBound.get());
        assertTrue(timestampParameterBound.get());

        assertTrue(capturedEvent[0].contains("INSERT_EXECUTION_FAILURE_EVENT"));
        assertNotNull(capturedTimestamp[0]);

        assertEquals(1, logger.getEvents().size());
        assertEquals(capturedEvent[0], logger.getEvents().get(0));
    }

    @Test
    void shouldPersistTimestampConsistentWithAuditEvent() {
        String[] capturedEvent = new String[1];
        Timestamp[] capturedTimestamp = new Timestamp[1];

        Connection connection = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        return Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[] { PreparedStatement.class },
                                (statementProxy, statementMethod, statementArgs) -> {

                                    if ("setString".equals(statementMethod.getName())
                                            && (int) statementArgs[0] == 1) {
                                        capturedEvent[0] = (String) statementArgs[1];
                                    }

                                    if ("setTimestamp".equals(statementMethod.getName())
                                            && (int) statementArgs[0] == 2) {
                                        capturedTimestamp[0] = (Timestamp) statementArgs[1];
                                    }

                                    if ("executeUpdate".equals(statementMethod.getName())) {
                                        return 1;
                                    }

                                    return null;
                                });
                    }

                    return null;
                });

        AuditLogger logger = new AuditLogger(() -> connection);

        logger.log("TIMESTAMP_CONSISTENCY_TEST");

        assertNotNull(capturedEvent[0]);
        assertNotNull(capturedTimestamp[0]);

        assertTrue(capturedEvent[0].contains("TIMESTAMP_CONSISTENCY_TEST"));

        String timestampText = capturedEvent[0].substring(
                1, capturedEvent[0].indexOf("]"));

        LocalDateTime eventTimestamp = LocalDateTime.parse(timestampText);

        assertEquals(
                Timestamp.valueOf(eventTimestamp),
                capturedTimestamp[0],
                "Database timestamp should match the timestamp in the audit event");

        assertEquals(capturedEvent[0], logger.getEvents().get(0));
    }

    @Test
    void shouldGenerateIndependentTimestampsForMultipleAuditEvents() {
        List<Timestamp> capturedTimestamps = new ArrayList<>();
        List<String> capturedEvents = new ArrayList<>();

        Connection connection = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        return Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[] { PreparedStatement.class },
                                (statementProxy, statementMethod, statementArgs) -> {

                                    if ("setString".equals(statementMethod.getName())
                                            && (int) statementArgs[0] == 1) {
                                        capturedEvents.add((String) statementArgs[1]);
                                    }

                                    if ("setTimestamp".equals(statementMethod.getName())
                                            && (int) statementArgs[0] == 2) {
                                        capturedTimestamps.add((Timestamp) statementArgs[1]);
                                    }

                                    if ("executeUpdate".equals(statementMethod.getName())) {
                                        return 1;
                                    }

                                    return null;
                                });
                    }

                    return null;
                });

        AuditLogger logger = new AuditLogger(() -> connection);

        logger.log("FIRST_TIMESTAMP_EVENT");
        logger.log("SECOND_TIMESTAMP_EVENT");

        assertEquals(2, capturedEvents.size());
        assertEquals(2, capturedTimestamps.size());

        assertTrue(capturedEvents.get(0).contains("FIRST_TIMESTAMP_EVENT"));
        assertTrue(capturedEvents.get(1).contains("SECOND_TIMESTAMP_EVENT"));

        assertNotNull(capturedTimestamps.get(0));
        assertNotNull(capturedTimestamps.get(1));

        for (int i = 0; i < capturedEvents.size(); i++) {
            String timestampText = capturedEvents.get(i).substring(
                    1, capturedEvents.get(i).indexOf("]"));

            LocalDateTime eventTimestamp = LocalDateTime.parse(timestampText);

            assertEquals(
                    Timestamp.valueOf(eventTimestamp),
                    capturedTimestamps.get(i));
        }

        assertEquals(2, logger.getEvents().size());
    }

    @Test
    void shouldMaintainTimestampConsistencyDuringConcurrentLogging() {
        int threadCount = 10;
        int eventsPerThread = 20;
        int totalEvents = threadCount * eventsPerThread;

        List<String> persistedEvents = Collections.synchronizedList(new ArrayList<>());

        Map<String, Timestamp> persistedRecords = new ConcurrentHashMap<>();

        Connection connection = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        String[] eventMessage = new String[1];
                        Timestamp[] eventTimestamp = new Timestamp[1];

                        return Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[] { PreparedStatement.class },
                                (statementProxy, statementMethod, statementArgs) -> {

                                    if ("setString".equals(statementMethod.getName())
                                            && (int) statementArgs[0] == 1) {
                                        eventMessage[0] = (String) statementArgs[1];
                                    }

                                    if ("setTimestamp".equals(statementMethod.getName())
                                            && (int) statementArgs[0] == 2) {
                                        eventTimestamp[0] = (Timestamp) statementArgs[1];
                                    }

                                    if ("executeUpdate".equals(statementMethod.getName())) {
                                        persistedEvents.add(eventMessage[0]);
                                        persistedRecords.put(
                                                eventMessage[0], eventTimestamp[0]);
                                        return 1;
                                    }

                                    return null;
                                });
                    }

                    return null;
                });

        AuditLogger logger = new AuditLogger(() -> connection);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new ArrayList<>();

            for (int i = 0; i < threadCount; i++) {
                final int threadId = i;

                futures.add(executor.submit(() -> {
                    try {
                        startLatch.await();

                        for (int j = 0; j < eventsPerThread; j++) {
                            logger.log("CONCURRENT_TIMESTAMP_THREAD_"
                                    + threadId + "_EVENT_" + j);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }));
            }

            startLatch.countDown();

            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }

            List<String> memoryEvents = logger.getEvents();

            assertEquals(totalEvents, memoryEvents.size());
            assertEquals(totalEvents, persistedEvents.size());
            assertEquals(totalEvents, persistedRecords.size());

            assertEquals(
                    totalEvents,
                    new HashSet<>(persistedEvents).size(),
                    "Duplicate persisted events detected");

            for (String event : persistedEvents) {
                Timestamp databaseTimestamp = persistedRecords.get(event);

                assertNotNull(databaseTimestamp);

                String timestampText = event.substring(1, event.indexOf("]"));
                LocalDateTime eventTimestamp = LocalDateTime.parse(timestampText);

                assertEquals(
                        Timestamp.valueOf(eventTimestamp),
                        databaseTimestamp,
                        "Timestamp mismatch for persisted event: " + event);
            }

            for (String event : memoryEvents) {
                assertTrue(
                        persistedRecords.containsKey(event),
                        "Memory event was not persisted: " + event);
            }

        } catch (Exception e) {
            throw new AssertionError(
                    "Concurrent timestamp consistency test failed", e);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldPreserveTimestampIntegrityDuringConcurrentDatabaseFailures() {
        int threadCount = 10;
        int eventsPerThread = 20;
        int totalEvents = threadCount * eventsPerThread;

        AtomicInteger connectionAttempts = new AtomicInteger();

        AuditLogger logger = new AuditLogger(() -> {
            connectionAttempts.incrementAndGet();
            throw new SQLException("Simulated concurrent database failure");
        }, 0);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new ArrayList<>();

            for (int i = 0; i < threadCount; i++) {
                final int threadId = i;

                futures.add(executor.submit(() -> {
                    try {
                        startLatch.await();

                        for (int j = 0; j < eventsPerThread; j++) {
                            try {
                                logger.log(
                                        "FAILED_TIMESTAMP_THREAD_"
                                                + threadId + "_EVENT_" + j);
                            } catch (IllegalStateException expected) {
                                // Database failure is expected.
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }));
            }

            startLatch.countDown();

            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }

            List<String> events = logger.getEvents();

            assertEquals(totalEvents, events.size());
            assertEquals(totalEvents, connectionAttempts.get());

            assertEquals(
                    totalEvents,
                    new HashSet<>(events).size(),
                    "Duplicate audit events detected");

            for (String event : events) {
                assertTrue(event.startsWith("["));
                assertTrue(event.contains("FAILED_TIMESTAMP_THREAD_"));

                String timestampText = event.substring(
                        1, event.indexOf("]"));

                LocalDateTime timestamp = LocalDateTime.parse(timestampText);

                assertNotNull(timestamp);
            }

        } catch (Exception e) {
            throw new AssertionError(
                    "Concurrent timestamp failure integrity test failed", e);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldMaintainConcurrentPersistenceOrderingAndDataIntegrity() {
        int threadCount = 10;
        int eventsPerThread = 20;
        int totalEvents = threadCount * eventsPerThread;

        List<String> persistedEvents = Collections.synchronizedList(new ArrayList<>());

        Map<String, Timestamp> persistedRecords = new ConcurrentHashMap<>();

        Connection connection = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        String[] eventMessage = new String[1];
                        Timestamp[] eventTimestamp = new Timestamp[1];

                        return Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[] { PreparedStatement.class },
                                (statementProxy, statementMethod, statementArgs) -> {

                                    if ("setString".equals(statementMethod.getName())
                                            && (int) statementArgs[0] == 1) {
                                        eventMessage[0] = (String) statementArgs[1];
                                    }

                                    if ("setTimestamp".equals(statementMethod.getName())
                                            && (int) statementArgs[0] == 2) {
                                        eventTimestamp[0] = (Timestamp) statementArgs[1];
                                    }

                                    if ("executeUpdate".equals(statementMethod.getName())) {
                                        persistedEvents.add(eventMessage[0]);
                                        persistedRecords.put(
                                                eventMessage[0],
                                                eventTimestamp[0]);
                                        return 1;
                                    }

                                    return null;
                                });
                    }

                    return null;
                });

        AuditLogger logger = new AuditLogger(() -> connection);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new ArrayList<>();

            for (int i = 0; i < threadCount; i++) {
                final int threadId = i;

                futures.add(executor.submit(() -> {
                    try {
                        startLatch.await();

                        for (int j = 0; j < eventsPerThread; j++) {
                            logger.log(
                                    "PERSISTENCE_ORDER_THREAD_"
                                            + threadId + "_EVENT_" + j);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }));
            }

            startLatch.countDown();

            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }

            List<String> memoryEvents = logger.getEvents();

            assertEquals(totalEvents, memoryEvents.size());
            assertEquals(totalEvents, persistedEvents.size());
            assertEquals(totalEvents, persistedRecords.size());

            assertEquals(
                    totalEvents,
                    new HashSet<>(persistedEvents).size(),
                    "Duplicate persisted events detected");

            assertEquals(
                    new HashSet<>(memoryEvents),
                    new HashSet<>(persistedEvents),
                    "Memory and persisted event sets do not match");

            for (String event : persistedEvents) {
                Timestamp databaseTimestamp = persistedRecords.get(event);

                assertNotNull(databaseTimestamp);

                String timestampText = event.substring(1, event.indexOf("]"));

                LocalDateTime eventTimestamp = LocalDateTime.parse(timestampText);

                assertEquals(
                        Timestamp.valueOf(eventTimestamp),
                        databaseTimestamp,
                        "Timestamp mismatch for event: " + event);
            }

            for (int threadId = 0; threadId < threadCount; threadId++) {
                int previousIndex = -1;

                for (int eventNumber = 0; eventNumber < eventsPerThread; eventNumber++) {

                    String expectedEvent = "PERSISTENCE_ORDER_THREAD_"
                            + threadId + "_EVENT_" + eventNumber;

                    String matchingEvent = persistedEvents.stream()
                            .filter(event -> event.endsWith(expectedEvent))
                            .findFirst()
                            .orElse(null);

                    assertNotNull(
                            matchingEvent,
                            "Missing persisted event: " + expectedEvent);

                    int currentIndex = persistedEvents.indexOf(matchingEvent);

                    assertTrue(
                            currentIndex > previousIndex,
                            "Per-thread persistence order was not preserved: "
                                    + expectedEvent);

                    previousIndex = currentIndex;
                }
            }

        } catch (Exception e) {
            throw new AssertionError(
                    "Concurrent persistence ordering test failed", e);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldMaintainConnectionIsolationAndResourceCleanupDuringConcurrentLogging() {
        int threadCount = 10;
        int eventsPerThread = 20;
        int totalEvents = threadCount * eventsPerThread;

        AtomicInteger connectionAttempts = new AtomicInteger();
        AtomicInteger connectionCloses = new AtomicInteger();
        AtomicInteger statementCloses = new AtomicInteger();
        AtomicInteger persistedEvents = new AtomicInteger();

        Set<Integer> connectionIds = ConcurrentHashMap.newKeySet();

        AuditLogger logger = new AuditLogger(() -> {
            int connectionId = connectionAttempts.incrementAndGet();

            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[] { Connection.class },
                    (proxy, method, args) -> {

                        if ("prepareStatement".equals(method.getName())) {
                            return Proxy.newProxyInstance(
                                    PreparedStatement.class.getClassLoader(),
                                    new Class<?>[] { PreparedStatement.class },
                                    (statementProxy, statementMethod, statementArgs) -> {

                                        if ("executeUpdate".equals(
                                                statementMethod.getName())) {
                                            persistedEvents.incrementAndGet();
                                            return 1;
                                        }

                                        if ("close".equals(
                                                statementMethod.getName())) {
                                            statementCloses.incrementAndGet();
                                            return null;
                                        }

                                        return null;
                                    });
                        }

                        if ("close".equals(method.getName())) {
                            connectionCloses.incrementAndGet();
                            return null;
                        }

                        return null;
                    });
        });

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new ArrayList<>();

            for (int i = 0; i < threadCount; i++) {
                final int threadId = i;

                futures.add(executor.submit(() -> {
                    try {
                        startLatch.await();

                        for (int j = 0; j < eventsPerThread; j++) {
                            logger.log(
                                    "RESOURCE_ISOLATION_THREAD_"
                                            + threadId + "_EVENT_" + j);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }));
            }

            startLatch.countDown();

            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }

            List<String> events = logger.getEvents();

            assertEquals(totalEvents, events.size());
            assertEquals(totalEvents, connectionAttempts.get());
            assertEquals(totalEvents, connectionCloses.get());
            assertEquals(totalEvents, statementCloses.get());
            assertEquals(totalEvents, persistedEvents.get());

            assertEquals(
                    totalEvents,
                    new HashSet<>(events).size(),
                    "Duplicate audit events detected");

            for (int threadId = 0; threadId < threadCount; threadId++) {
                for (int eventNumber = 0; eventNumber < eventsPerThread; eventNumber++) {

                    String expectedEvent = "RESOURCE_ISOLATION_THREAD_"
                            + threadId + "_EVENT_" + eventNumber;

                    assertTrue(
                            events.stream().anyMatch(event -> event.endsWith(expectedEvent)),
                            "Missing audit event: " + expectedEvent);
                }
            }

        } catch (Exception e) {
            throw new AssertionError(
                    "Concurrent connection isolation test failed", e);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldRecoverFromConcurrentDatabaseFailuresAndPersistSubsequentEvents() {
        int threadCount = 10;
        int eventsPerThread = 20;
        int totalEvents = threadCount * eventsPerThread;
        int failureLimit = 100;

        AtomicInteger connectionAttempts = new AtomicInteger();
        AtomicInteger successfulPersistence = new AtomicInteger();

        AuditLogger logger = new AuditLogger(() -> {
            int attempt = connectionAttempts.incrementAndGet();

            if (attempt <= failureLimit) {
                throw new SQLException("Simulated database connection failure", "08006");
            }

            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[] { Connection.class },
                    (proxy, method, args) -> {
                        if ("prepareStatement".equals(method.getName())) {
                            return Proxy.newProxyInstance(
                                    PreparedStatement.class.getClassLoader(),
                                    new Class<?>[] { PreparedStatement.class },
                                    (statementProxy, statementMethod, statementArgs) -> {
                                        if ("executeUpdate".equals(
                                                statementMethod.getName())) {
                                            successfulPersistence.incrementAndGet();
                                            return 1;
                                        }

                                        return null;
                                    });
                        }

                        return null;
                    });
        }, 0);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        try {
            List<Future<?>> futures = new ArrayList<>();

            for (int i = 0; i < threadCount; i++) {
                final int threadId = i;

                futures.add(executor.submit(() -> {
                    try {
                        startLatch.await();

                        for (int j = 0; j < eventsPerThread; j++) {
                            try {
                                logger.log(
                                        "RECOVERY_THREAD_"
                                                + threadId + "_EVENT_" + j);
                            } catch (IllegalStateException expected) {
                                // Initial database failures are expected.
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }));
            }

            startLatch.countDown();

            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }

            List<String> events = logger.getEvents();

            assertEquals(totalEvents, events.size());
            assertEquals(totalEvents, connectionAttempts.get());

            assertEquals(
                    totalEvents - failureLimit,
                    successfulPersistence.get(),
                    "Unexpected successful persistence count");

            assertEquals(
                    totalEvents,
                    new HashSet<>(events).size(),
                    "Duplicate events detected");

            assertTrue(
                    connectionAttempts.get() > failureLimit,
                    "Database recovery was not reached");

            for (int threadId = 0; threadId < threadCount; threadId++) {
                for (int eventNumber = 0; eventNumber < eventsPerThread; eventNumber++) {

                    String expectedEvent = "RECOVERY_THREAD_"
                            + threadId + "_EVENT_" + eventNumber;

                    assertTrue(
                            events.stream().anyMatch(event -> event.endsWith(expectedEvent)),
                            "Missing retained event: " + expectedEvent);
                }
            }

        } catch (Exception e) {
            throw new AssertionError(
                    "Concurrent database recovery test failed", e);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldStopRetryingAfterConfiguredMaximumAttempts() {
        AtomicInteger connectionAttempts = new AtomicInteger();

        AuditLogger logger = new AuditLogger(() -> {
            connectionAttempts.incrementAndGet();
            throw new SQLException(
                    "Simulated persistent database failure",
                    "08006");
        }, 1);

        IllegalStateException failure = assertThrows(
                IllegalStateException.class,
                () -> logger.log("CONFIGURED_RETRY_LIMIT_EVENT"));

        assertEquals(
                "Failed to persist audit event",
                failure.getMessage());
        assertEquals(2, connectionAttempts.get());
        assertEquals(1, logger.getEvents().size());
        assertTrue(logger.getEvents().get(0).endsWith("CONFIGURED_RETRY_LIMIT_EVENT"));
    }

    @Test
    void shouldRetryTransientSqlFailureAndRecoverSuccessfully() {
        AtomicInteger connectionAttempts = new AtomicInteger();
        List<String> persistedEvents = new ArrayList<>();

        AuditLogger logger = new AuditLogger(() -> {
            int attempt = connectionAttempts.incrementAndGet();
            if (attempt == 1) {
                throw new SQLException("Temporary connection failure", "08006");
            }
            return createMockConnection(persistedEvents);
        }, 2);

        assertDoesNotThrow(() -> logger.log("DAY86_TRANSIENT_RECOVERY_EVENT"));

        assertEquals(2, connectionAttempts.get(),
                "A transient failure should be retried once before succeeding");
        assertEquals(1, logger.getEvents().size());
        assertEquals(1, persistedEvents.size());
        assertTrue(persistedEvents.get(0).contains("DAY86_TRANSIENT_RECOVERY_EVENT"));
    }

    @Test
    void shouldNotRetryPermanentSqlFailure() {
        AtomicInteger connectionAttempts = new AtomicInteger();
        SQLException permanentFailure = new SQLException("Invalid SQL syntax", "42000");

        AuditLogger logger = new AuditLogger(() -> {
            connectionAttempts.incrementAndGet();
            throw permanentFailure;
        }, 3);

        IllegalStateException thrown = assertThrows(
                IllegalStateException.class,
                () -> logger.log("DAY86_PERMANENT_FAILURE_EVENT"));

        assertEquals(1, connectionAttempts.get(),
                "A permanent SQL failure must not be retried");
        assertSame(permanentFailure, thrown.getCause());
        assertEquals("Failed to persist audit event", thrown.getMessage());
        assertEquals(1, logger.getEvents().size(),
                "Failed audit event should remain in memory");
        assertTrue(logger.getEvents().get(0).contains("DAY86_PERMANENT_FAILURE_EVENT"));
    }

    @Test
    void shouldRespectMaximumRetryCountForTransientSqlFailures() {
        AtomicInteger connectionAttempts = new AtomicInteger();
        SQLException lastFailure = new SQLException(
                "Temporary database outage", "08006");

        AuditLogger logger = new AuditLogger(() -> {
            connectionAttempts.incrementAndGet();
            throw lastFailure;
        }, 2);

        IllegalStateException thrown = assertThrows(
                IllegalStateException.class,
                () -> logger.log("DAY86_TRANSIENT_RETRY_LIMIT_EVENT"));

        assertEquals(3, connectionAttempts.get(),
                "Two retries means three total attempts");
        assertSame(lastFailure, thrown.getCause());
        assertEquals("Failed to persist audit event", thrown.getMessage());
        assertEquals(1, logger.getEvents().size());
        assertTrue(logger.getEvents().get(0).contains("DAY86_TRANSIENT_RETRY_LIMIT_EVENT"));
    }

    @Test
    void shouldCalculateExponentialRetryBackoffCorrectly() {

        AuditLogger logger = new AuditLogger(
                () -> {
                    throw new SQLException("Test failure");
                },
                3,
                500,
                4000,
                2.0);

        assertEquals(1000, logger.calculateNextRetryDelay(500));
        assertEquals(2000, logger.calculateNextRetryDelay(1000));
        assertEquals(4000, logger.calculateNextRetryDelay(2000));
    }

    @Test
    void shouldNeverExceedMaximumRetryDelay() {

        AuditLogger logger = new AuditLogger(
                () -> {
                    throw new SQLException("Test failure");
                },
                3,
                500,
                4000,
                2.0);

        assertEquals(4000, logger.calculateNextRetryDelay(2000));
        assertEquals(4000, logger.calculateNextRetryDelay(4000));
        assertEquals(4000, logger.calculateNextRetryDelay(5000));
    }

    @Test
    void shouldSupportZeroRetryDelay() {

        AuditLogger logger = new AuditLogger(
                () -> {
                    throw new SQLException("Test failure");
                },
                3,
                0,
                4000,
                2.0);

        assertEquals(0, logger.calculateNextRetryDelay(0));
    }

    @Test
    void shouldRestoreInterruptStatusWhenRetryIsInterrupted() {

        AtomicInteger connectionAttempts = new AtomicInteger();
        AtomicBoolean interruptStatusRestored = new AtomicBoolean(false);

        AuditLogger logger = new AuditLogger(
                () -> {
                    connectionAttempts.incrementAndGet();

                    throw new SQLException(
                            "Simulated connection failure",
                            "08006");
                },
                3,
                5000,
                10000,
                2.0);

        Thread testThread = new Thread(() -> {

            try {
                logger.log("INTERRUPTED_RETRY_TEST");

                fail("Expected retry interruption exception");

            } catch (IllegalStateException exception) {

                assertEquals(
                        "Audit event persistence interrupted",
                        exception.getMessage());

                interruptStatusRestored.set(
                        Thread.currentThread().isInterrupted());
            }
        });

        testThread.start();

        try {
            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(5);

            while (connectionAttempts.get() == 0
                    && System.nanoTime() < deadline) {
                Thread.yield();
            }

            assertEquals(1, connectionAttempts.get());

            testThread.interrupt();

            testThread.join(5000);

            assertFalse(
                    testThread.isAlive(),
                    "Thread should terminate after interruption");

            assertTrue(
                    interruptStatusRestored.get(),
                    "Interrupt status should be restored");

            assertEquals(
                    1,
                    connectionAttempts.get(),
                    "No additional retry should occur");

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            fail("Test thread was unexpectedly interrupted");
        }
    }

    @Test
    void shouldTrackMetricsForSuccessfulAuditEvent() {
        AuditLogger logger = new AuditLogger(
                () -> createMockConnection(new ArrayList<>()),
                0,
                0,
                0,
                2.0);

        logger.log("Metrics success test");

        AuditLoggerMetrics.Snapshot metrics = logger.getMetrics();

        assertEquals(1, metrics.totalEvents());
        assertEquals(1, metrics.totalDatabaseAttempts());
        assertEquals(1, metrics.successfulEvents());
        assertEquals(0, metrics.failedEvents());
        assertEquals(0, metrics.retryAttempts());
        assertEquals(0, metrics.transientFailures());
        assertEquals(0, metrics.permanentFailures());
    }

    @Test
    void shouldTrackMetricsForSuccessfulRetryAfterTransientFailure() {
        AtomicInteger attempts = new AtomicInteger();
        List<String> persistedEvents = new ArrayList<>();

        ConnectionProvider provider = () -> {
            if (attempts.getAndIncrement() == 0) {
                throw new SQLException(
                        "Temporary database failure",
                        "08006");
            }

            return createMockConnection(persistedEvents);
        };

        AuditLogger logger = new AuditLogger(
                provider,
                1,
                0,
                0,
                2.0);

        logger.log("Metrics retry test");

        AuditLoggerMetrics.Snapshot metrics = logger.getMetrics();

        assertEquals(1, metrics.totalEvents());
        assertEquals(2, metrics.totalDatabaseAttempts());
        assertEquals(1, metrics.successfulEvents());
        assertEquals(0, metrics.failedEvents());
        assertEquals(1, metrics.retryAttempts());
        assertEquals(1, metrics.transientFailures());
        assertEquals(0, metrics.permanentFailures());
    }

    @Test
    void shouldTrackMetricsForPermanentDatabaseFailure() {
        ConnectionProvider provider = () -> {
            throw new SQLException(
                    "Invalid SQL operation",
                    "42000");
        };

        AuditLogger logger = new AuditLogger(
                provider,
                3,
                0,
                0,
                2.0);

        assertThrows(
                IllegalStateException.class,
                () -> logger.log("Metrics permanent failure test"));

        AuditLoggerMetrics.Snapshot metrics = logger.getMetrics();

        assertEquals(1, metrics.totalEvents());
        assertEquals(1, metrics.totalDatabaseAttempts());
        assertEquals(0, metrics.successfulEvents());
        assertEquals(1, metrics.failedEvents());
        assertEquals(0, metrics.retryAttempts());
        assertEquals(0, metrics.transientFailures());
        assertEquals(1, metrics.permanentFailures());
    }

    @Test
    void shouldTrackMetricsWhenTransientRetriesAreExhausted() {
        AtomicInteger attempts = new AtomicInteger();

        ConnectionProvider provider = () -> {
            attempts.incrementAndGet();

            throw new SQLException(
                    "Database temporarily unavailable",
                    "08006");
        };

        AuditLogger logger = new AuditLogger(
                provider,
                2,
                0,
                0,
                2.0);

        assertThrows(
                IllegalStateException.class,
                () -> logger.log("Metrics retry exhaustion test"));

        AuditLoggerMetrics.Snapshot metrics = logger.getMetrics();

        assertEquals(1, metrics.totalEvents());
        assertEquals(3, metrics.totalDatabaseAttempts());
        assertEquals(0, metrics.successfulEvents());
        assertEquals(1, metrics.failedEvents());
        assertEquals(2, metrics.retryAttempts());
        assertEquals(3, metrics.transientFailures());
        assertEquals(0, metrics.permanentFailures());
        assertEquals(3, attempts.get());
    }

    @Test
    void shouldMaintainAccurateMetricsDuringConcurrentFailures()
            throws InterruptedException {

        int threadCount = 10;
        int eventsPerThread = 20;

        AuditLogger logger = new AuditLogger(
                () -> {
                    throw new SQLException(
                            "Permanent database failure",
                            "42000");
                },
                0,
                0,
                0,
                2.0);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch completionLatch = new CountDownLatch(threadCount);

        for (int i = 0; i < threadCount; i++) {
            final int threadId = i;

            executor.submit(() -> {
                try {
                    startLatch.await();

                    for (int j = 0; j < eventsPerThread; j++) {
                        try {
                            logger.log(
                                    "Concurrent metrics event "
                                            + threadId + "-" + j);
                        } catch (IllegalStateException ignored) {
                            // Expected permanent database failure.
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    completionLatch.countDown();
                }
            });
        }

        startLatch.countDown();

        assertTrue(completionLatch.await(10, TimeUnit.SECONDS));

        executor.shutdown();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));

        AuditLoggerMetrics.Snapshot metrics = logger.getMetrics();

        long expectedEvents = (long) threadCount * eventsPerThread;

        assertEquals(expectedEvents, metrics.totalEvents());
        assertEquals(expectedEvents, metrics.totalDatabaseAttempts());
        assertEquals(0, metrics.successfulEvents());
        assertEquals(expectedEvents, metrics.failedEvents());
        assertEquals(0, metrics.retryAttempts());
        assertEquals(0, metrics.transientFailures());
        assertEquals(expectedEvents, metrics.permanentFailures());
    }
    
}
