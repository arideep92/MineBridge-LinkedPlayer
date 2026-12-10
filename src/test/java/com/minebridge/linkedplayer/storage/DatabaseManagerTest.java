package com.minebridge.linkedplayer.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseManagerTest {
    @TempDir
    Path tempDir;

    @Test
    void initializesSchemaAndCommitsAndRollsBack() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("commit.db"));
        db.initialize();

        db.inWriteTransaction(connection -> {
            try (var statement = connection.prepareStatement("""
                INSERT INTO permanent_links
                (discord_snowflake, minecraft_uuid, linked_at)
                VALUES (?, ?, ?)
                """)) {
                statement.setString(1, "discord-1");
                statement.setString(2, "uuid-1");
                statement.setLong(3, 100);
                statement.executeUpdate();
            }
            return null;
        }).join();

        assertThrows(CompletionException.class, () ->
            db.inWriteTransaction(connection -> {
                try (var statement = connection.prepareStatement("""
                    INSERT INTO permanent_links
                    (discord_snowflake, minecraft_uuid, linked_at)
                    VALUES (?, ?, ?)
                    """)) {
                    statement.setString(1, "discord-2");
                    statement.setString(2, "uuid-2");
                    statement.setLong(3, 100);
                    statement.executeUpdate();
                }
                throw new SQLException("operation failure");
            }).join());

        int mappings = db.inWriteTransaction(connection -> {
            try (var statement = connection.prepareStatement(
                "SELECT count(*) FROM permanent_links");
                 var result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }).join();
        assertEquals(1, mappings);
        db.shutdown();
    }

    @Test
    void uniqueDiscordAndMinecraftConstraintsAreEnforced() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("unique.db"));
        db.initialize();
        db.inWriteTransaction(connection -> {
            connection.prepareStatement("""
                INSERT INTO permanent_links
                (discord_snowflake, minecraft_uuid, linked_at)
                VALUES ('d1', 'u1', 1)
                """).execute();
            return null;
        }).join();

        assertThrows(CompletionException.class,
            () -> db.inWriteTransaction(connection -> {
                connection.prepareStatement("""
                    INSERT INTO permanent_links
                    (discord_snowflake, minecraft_uuid, linked_at)
                    VALUES ('d1', 'u2', 2)
                    """).execute();
                return null;
            }).join());
        assertThrows(CompletionException.class,
            () -> db.inWriteTransaction(connection -> {
                connection.prepareStatement("""
                    INSERT INTO permanent_links
                    (discord_snowflake, minecraft_uuid, linked_at)
                    VALUES ('d2', 'u1', 2)
                    """).execute();
                return null;
            }).join());
        db.shutdown();
    }

    @Test
    void concurrentWriterSubmissionsAllComplete() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("many-writers.db"));
        db.initialize();
        ExecutorService callers = Executors.newFixedThreadPool(8);
        try {
            List<CompletableFuture<Integer>> futures = new CopyOnWriteArrayList<>();
            List<java.util.concurrent.Future<?>> submissions = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                final int value = i;
                submissions.add(callers.submit(() -> futures.add(db.submit(() -> value))));
            }
            for (var submission : submissions) {
                submission.get(2, TimeUnit.SECONDS);
            }
            List<Integer> values = futures.stream()
                .map(future -> future.join())
                .sorted()
                .toList();
            assertEquals(java.util.stream.IntStream.range(0, 40).boxed().toList(), values);
        } finally {
            callers.shutdownNow();
            db.shutdown();
        }
    }

    @Test
    void submissionRacingShutdownCompletesEveryReturnedFuture() throws Exception {
        DatabaseManager db = testDatabase(
            tempDir.resolve("admission-race.db"), new JdbcPlan(), 100, 100);
        db.initialize();
        ExecutorService callers = Executors.newFixedThreadPool(6);
        CountDownLatch ready = new CountDownLatch(5);
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Integer>> returned = new CopyOnWriteArrayList<>();
        try {
            List<java.util.concurrent.Future<?>> producers = new ArrayList<>();
            for (int producer = 0; producer < 4; producer++) {
                final int base = producer * 50;
                producers.add(callers.submit(() -> {
                    ready.countDown();
                    start.await();
                    for (int i = 0; i < 50; i++) {
                        int value = base + i;
                        returned.add(db.submit(() -> value));
                    }
                    return null;
                }));
            }
            producers.add(callers.submit(() -> {
                ready.countDown();
                start.await();
                db.shutdown();
                return null;
            }));

            assertTrue(ready.await(1, TimeUnit.SECONDS));
            start.countDown();
            for (var producer : producers) {
                producer.get(3, TimeUnit.SECONDS);
            }
            assertEquals(200, returned.size());
            assertTrue(returned.stream().allMatch(CompletableFuture::isDone));
        } finally {
            callers.shutdownNow();
            db.shutdown();
        }
    }

    @Test
    void executorRejectionCompletesFutureExceptionally() {
        ExecutorService stopped = Executors.newSingleThreadExecutor();
        stopped.shutdown();
        DatabaseManager db = new DatabaseManager(
            tempDir.resolve("rejected.db"), 5000, stopped);

        CompletableFuture<Integer> future = db.submit(() -> 1);
        assertTrue(future.isCompletedExceptionally());
        assertInstanceOf(IllegalStateException.class,
            future.handle((value, failure) -> failure).join());
        db.shutdown();
    }

    @Test
    void sqliteWriterReportsBusyLockAfterConfiguredTimeoutAndRemainsUsable()
        throws Exception {
        Path path = tempDir.resolve("busy-lock.db");
        DatabaseManager db = new DatabaseManager(
            path, 100, Executors.newSingleThreadExecutor());
        db.initialize();
        try (Connection blocker = DriverManager.getConnection("jdbc:sqlite:" + path);
             Statement statement = blocker.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");
            CompletionException failure = assertThrows(CompletionException.class,
                () -> db.inWriteTransaction(connection -> {
                    connection.prepareStatement("""
                        INSERT INTO permanent_links
                        (discord_snowflake, minecraft_uuid, linked_at)
                        VALUES ('locked-discord', 'locked-uuid', 1)
                        """).executeUpdate();
                    return null;
                }).join());
            assertInstanceOf(SQLException.class, failure.getCause());
            assertTrue(failure.getCause().getMessage().toLowerCase().contains("locked")
                || failure.getCause().getMessage().toLowerCase().contains("busy"));
            statement.execute("ROLLBACK");
            assertEquals(1, db.inWriteTransaction(connection -> 1).join());
        } finally {
            db.shutdown();
        }
    }

    @Test
    void callerCanCancelOnlyWriterTasksThatHaveNotStarted() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("caller-cancel.db"));
        db.initialize();
        CountDownLatch runningStarted = new CountDownLatch(1);
        CountDownLatch releaseRunning = new CountDownLatch(1);
        AtomicBoolean queuedOperationRan = new AtomicBoolean();
        try {
            CompletableFuture<Integer> running = db.submit(() -> {
                runningStarted.countDown();
                releaseRunning.await();
                return 1;
            });
            assertTrue(runningStarted.await(1, TimeUnit.SECONDS));

            CompletableFuture<Integer> queued = db.submit(() -> {
                queuedOperationRan.set(true);
                return 2;
            });

            assertFalse(running.cancel(true));
            assertTrue(queued.cancel(true));
            assertTrue(queued.isCancelled());
            releaseRunning.countDown();
            assertEquals(1, running.get(1, TimeUnit.SECONDS));
            assertFalse(queuedOperationRan.get());
        } finally {
            releaseRunning.countDown();
            db.shutdown();
        }
    }

    @Test
    void gracefulShutdownExecutesCheckpointAndCloseSentinel() {
        AtomicBoolean checkpointed = new AtomicBoolean();
        AtomicBoolean closed = new AtomicBoolean();
        DatabaseManager db = new DatabaseManager(
            tempDir.resolve("graceful.db"), 5000, Executors.newSingleThreadExecutor(),
            new DatabaseManager.CleanupActions() {
                @Override
                public void checkpoint() {
                    checkpointed.set(true);
                }

                @Override
                public void close() {
                    closed.set(true);
                }
            });

        db.shutdown();
        assertTrue(checkpointed.get());
        assertTrue(closed.get());
        assertEquals(null, db.cleanupFailure());
        db.shutdown();
    }

    @Test
    void asynchronousShutdownStopsAdmissionWithoutWaitingOnInFlightWork() throws Exception {
        JdbcPlan plan = new JdbcPlan();
        DatabaseManager db = testDatabase(
            tempDir.resolve("async-shutdown.db"), plan, 100, 100);
        db.initialize();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        plan.closedLatch = closed;
        CompletableFuture<Integer> running = db.submit(() -> {
            started.countDown();
            while (true) {
                try {
                    release.await();
                    return 1;
                } catch (InterruptedException expected) {
                    // This test holds the writer until the asynchronous waiter returns.
                }
            }
        });
        assertTrue(started.await(1, TimeUnit.SECONDS));

        long startNanos = System.nanoTime();
        CompletableFuture<Void> shutdown = db.shutdownAsync();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertTrue(elapsedMillis < 100, "shutdown request must not wait for writer operations");
        assertTrue(db.submit(() -> 2).isCompletedExceptionally());
        assertThrows(java.util.concurrent.ExecutionException.class,
            () -> shutdown.get(1, TimeUnit.SECONDS));
        release.countDown();
        assertTrue(closed.await(2, TimeUnit.SECONDS));
        assertTrue(running.isCompletedExceptionally());
    }

    @Test
    void shutdownCallerInterruptionIsRestored() throws Exception {
        DatabaseManager db = testDatabase(
            tempDir.resolve("interrupted-caller.db"), new JdbcPlan(), 400, 200);
        db.initialize();
        CountDownLatch taskStarted = new CountDownLatch(1);
        db.submit(() -> {
            taskStarted.countDown();
            Thread.sleep(1000);
            return 1;
        });
        assertTrue(taskStarted.await(1, TimeUnit.SECONDS));

        AtomicBoolean interruptRestored = new AtomicBoolean();
        Thread caller = new Thread(() -> {
            db.shutdown();
            interruptRestored.set(Thread.currentThread().isInterrupted());
        });
        caller.start();
        Thread.sleep(50);
        caller.interrupt();
        caller.join(2000);

        assertFalse(caller.isAlive());
        assertTrue(interruptRestored.get());
    }

    @Test
    void unresponsiveTaskGetsIndeterminateOutcomeAndConnectionStaysOpen() throws Exception {
        JdbcPlan plan = new JdbcPlan();
        DatabaseManager db = testDatabase(
            tempDir.resolve("unresponsive.db"), plan, 50, 100);
        db.initialize();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch sentinelClosed = new CountDownLatch(1);
        plan.closedLatch = sentinelClosed;

        CompletableFuture<Integer> accepted = db.submit(() -> {
            started.countDown();
            while (true) {
                try {
                    release.await();
                    return 7;
                } catch (InterruptedException ignored) {
                    // This test operation deliberately ignores interruption.
                }
            }
        });
        assertTrue(started.await(1, TimeUnit.SECONDS));
        CompletableFuture<Integer> queuedAccepted = db.submit(() -> 8);

        db.shutdown();
        CompletionException failure =
            assertThrows(CompletionException.class, accepted::join);
        assertInstanceOf(DatabaseManager.OperationIndeterminateException.class,
            failure.getCause());
        CompletionException queuedFailure =
            assertThrows(CompletionException.class, queuedAccepted::join);
        assertInstanceOf(DatabaseManager.OperationCancelledException.class,
            queuedFailure.getCause());
        assertFalse(plan.closed.get());

        release.countDown();
        assertTrue(sentinelClosed.await(2, TimeUnit.SECONDS));
        assertTrue(plan.closed.get());
    }

    @Test
    void checkpointFailureDoesNotPreventCloseAttempt() throws Exception {
        JdbcPlan plan = new JdbcPlan();
        plan.failCheckpoint = true;
        DatabaseManager db = testDatabase(
            tempDir.resolve("checkpoint-fails.db"), plan, 100, 100);
        db.initialize();

        db.shutdown();

        assertTrue(plan.checkpointAttempted.get());
        assertTrue(plan.closed.get());
        assertNotNull(db.cleanupFailure());
    }

    @Test
    void shutdownWithoutSentinelExecutionIsReported() {
        ExecutorService stopped = Executors.newSingleThreadExecutor();
        stopped.shutdown();
        DatabaseManager db = new DatabaseManager(
            tempDir.resolve("no-sentinel.db"), 5000, stopped);
        db.shutdown();
        assertNotNull(db.cleanupFailure());
    }

    @Test
    void successfulRollbackPreservesOperationFailureAndKeepsConnectionUsable()
        throws Exception {
        JdbcPlan plan = new JdbcPlan();
        DatabaseManager db = testDatabase(
            tempDir.resolve("rollback-ok.db"), plan, 100, 100);
        db.initialize();
        SQLException operationFailure = new SQLException("operation failed");

        CompletionException thrown = assertThrows(CompletionException.class,
            () -> db.inWriteTransaction(connection -> {
                throw operationFailure;
            }).join());

        assertSame(operationFailure, thrown.getCause());
        assertEquals(1, plan.rollbacks.get());
        assertEquals(1, plan.autoCommitTrueCalls.get());
        assertFalse(db.isPoisoned());
        assertEquals(4, db.inWriteTransaction(connection -> 4).join());
        db.shutdown();
    }

    @Test
    void rollbackFailurePoisonsConnectionAndSkipsAutoCommitReset() throws Exception {
        JdbcPlan plan = new JdbcPlan();
        plan.failRollback = true;
        DatabaseManager db = testDatabase(
            tempDir.resolve("rollback-fails.db"), plan, 100, 100);
        db.initialize();
        SQLException operationFailure = new SQLException("original operation failure");

        CompletionException thrown = assertThrows(CompletionException.class,
            () -> db.inWriteTransaction(connection -> {
                throw operationFailure;
            }).join());

        assertSame(operationFailure, thrown.getCause());
        assertEquals(1, operationFailure.getSuppressed().length);
        assertTrue(db.isPoisoned());
        assertEquals(0, plan.autoCommitTrueCalls.get());
        CompletionException rejected = assertThrows(CompletionException.class,
            () -> db.inWriteTransaction(connection -> 1).join());
        assertInstanceOf(DatabaseManager.DatabasePoisonedException.class,
            rejected.getCause());
        db.shutdown();
    }

    @Test
    void autoCommitResetFailurePoisonsAndRejectsSubsequentOperations() throws Exception {
        JdbcPlan plan = new JdbcPlan();
        plan.failAutoCommitReset = true;
        DatabaseManager db = testDatabase(
            tempDir.resolve("reset-fails.db"), plan, 100, 100);
        db.initialize();

        assertThrows(CompletionException.class,
            () -> db.inWriteTransaction(connection -> "committed").join());
        assertEquals(1, plan.commits.get());
        assertTrue(db.isPoisoned());
        assertThrows(CompletionException.class,
            () -> db.inWriteTransaction(connection -> "must not run").join());
        db.shutdown();
    }

    @Test
    void writerThreadIsDaemon() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("daemon.db"));
        db.initialize();
        try {
            Thread writer = Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.isAlive()
                    && thread.getName().equals("minebridge-linkedplayer-db"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("writer thread not found"));
            assertTrue(writer.isDaemon(),
                "writer thread must be daemon so a stuck operation cannot block JVM exit");
        } finally {
            db.shutdown();
        }
    }

    @Test
    void queuedTaskCannotStartAfterShutdownClassification() throws Exception {
        // Deterministically parks the writer immediately before WriterTask.run()
        // for the queued task, then runs shutdown classification. The queued
        // task must be classified cancelled and must never execute, even when
        // its run() is finally released after shutdown has returned.
        JdbcPlan plan = new JdbcPlan();
        CountDownLatch sentinelClosed = new CountDownLatch(1);
        plan.closedLatch = sentinelClosed;
        PausingExecutor executor = new PausingExecutor();
        DatabaseManager db = new DatabaseManager(
            tempDir.resolve("classification.db"), 5000, executor, null,
            (databasePath, timeout) -> plan.connection(),
            TimeUnit.MILLISECONDS.toNanos(100), TimeUnit.MILLISECONDS.toNanos(100));
        db.initialize(); // executor submission 0

        CountDownLatch releaseBlocker = new CountDownLatch(1);
        CompletableFuture<Integer> blocker = db.submit(() -> { // submission 1
            releaseBlocker.await();
            return 1;
        });
        executor.pauseAtSubmission = 2;
        AtomicBoolean queuedRan = new AtomicBoolean();
        CompletableFuture<Integer> queued = db.submit(() -> { // submission 2
            queuedRan.set(true);
            return 2;
        });

        releaseBlocker.countDown();
        assertTrue(executor.atPause.await(2, TimeUnit.SECONDS),
            "writer should be parked before the queued task starts");
        assertEquals(1, blocker.get(2, TimeUnit.SECONDS));

        db.shutdown();

        assertTrue(queued.isDone(), "classified queued future must be terminal at shutdown return");
        CompletionException queuedFailure =
            assertThrows(CompletionException.class, queued::join);
        assertInstanceOf(DatabaseManager.OperationCancelledException.class,
            queuedFailure.getCause());
        assertFalse(queuedRan.get());

        executor.resume.countDown();
        assertTrue(sentinelClosed.await(2, TimeUnit.SECONDS),
            "sentinel should run after the parked wrapper is released");
        assertTrue(plan.closed.get());
        assertFalse(queuedRan.get(), "cancelled queued operation must never execute");
    }

    @Test
    void indeterminateOutcomeIsUnchangedWhenOperationLaterFinishes() throws Exception {
        JdbcPlan plan = new JdbcPlan();
        DatabaseManager db = testDatabase(
            tempDir.resolve("indeterminate-later.db"), plan, 50, 100);
        db.initialize();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch sentinelClosed = new CountDownLatch(1);
        plan.closedLatch = sentinelClosed;

        CompletableFuture<Integer> accepted = db.submit(() -> {
            started.countDown();
            while (true) {
                try {
                    release.await();
                    return 7;
                } catch (InterruptedException ignored) {
                    // Deliberately ignores interruption.
                }
            }
        });
        assertTrue(started.await(1, TimeUnit.SECONDS));

        db.shutdown();
        assertTrue(accepted.isDone());
        assertNotNull(db.cleanupFailure(),
            "cleanup failure must be reported when the writer outlives the deadlines");
        assertFalse(plan.closed.get());
        CompletionException before = assertThrows(CompletionException.class, accepted::join);
        assertInstanceOf(DatabaseManager.OperationIndeterminateException.class, before.getCause());

        release.countDown();
        assertTrue(sentinelClosed.await(2, TimeUnit.SECONDS));

        // The operation has now finished (and may have committed), but the
        // already-reported indeterminate outcome must not change to success.
        CompletionException after = assertThrows(CompletionException.class, accepted::join);
        assertInstanceOf(DatabaseManager.OperationIndeterminateException.class, after.getCause());
        assertTrue(accepted.isCompletedExceptionally());
    }

    private DatabaseManager testDatabase(
        Path path, JdbcPlan plan, long gracefulNanos, long forcedNanos) {
        return new DatabaseManager(
            path, 5000, Executors.newSingleThreadExecutor(), null,
            (databasePath, timeout) -> plan.connection(),
            TimeUnit.MILLISECONDS.toNanos(gracefulNanos),
            TimeUnit.MILLISECONDS.toNanos(forcedNanos));
    }

    /**
     * Single-thread delegating executor that parks the writer thread
     * immediately before running one chosen submission, simulating a task
     * that has been dequeued but whose {@code run()} has not started yet.
     */
    private static final class PausingExecutor extends AbstractExecutorService {
        private final ExecutorService delegate = Executors.newSingleThreadExecutor();
        private final AtomicInteger submissions = new AtomicInteger();
        private final CountDownLatch atPause = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private volatile int pauseAtSubmission = -1;

        @Override
        public void execute(Runnable command) {
            int index = submissions.getAndIncrement();
            if (index == pauseAtSubmission) {
                delegate.execute(() -> {
                    atPause.countDown();
                    while (true) {
                        try {
                            resume.await();
                            break;
                        } catch (InterruptedException ignored) {
                            // Shutdown interrupts the writer; stay parked until released.
                        }
                    }
                    command.run();
                });
            } else {
                delegate.execute(command);
            }
        }

        @Override public void shutdown() { delegate.shutdown(); }
        @Override public List<Runnable> shutdownNow() { return delegate.shutdownNow(); }
        @Override public boolean isShutdown() { return delegate.isShutdown(); }
        @Override public boolean isTerminated() { return delegate.isTerminated(); }
        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit)
            throws InterruptedException {
            return delegate.awaitTermination(timeout, unit);
        }
    }

    private static final class JdbcPlan {
        private final AtomicInteger rollbacks = new AtomicInteger();
        private final AtomicInteger commits = new AtomicInteger();
        private final AtomicInteger autoCommitTrueCalls = new AtomicInteger();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean checkpointAttempted = new AtomicBoolean();
        private volatile boolean failRollback;
        private volatile boolean failAutoCommitReset;
        private volatile boolean failCheckpoint;
        private volatile CountDownLatch closedLatch = new CountDownLatch(0);

        private Connection connection() {
            return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "createStatement" -> statement();
                    case "setAutoCommit" -> {
                        boolean autoCommit = (boolean) args[0];
                        if (autoCommit) {
                            autoCommitTrueCalls.incrementAndGet();
                            if (failAutoCommitReset) {
                                throw new SQLException("reset failure");
                            }
                        }
                        yield null;
                    }
                    case "commit" -> {
                        commits.incrementAndGet();
                        yield null;
                    }
                    case "rollback" -> {
                        rollbacks.incrementAndGet();
                        if (failRollback) {
                            throw new SQLException("rollback failure");
                        }
                        yield null;
                    }
                    case "close" -> {
                        closed.set(true);
                        closedLatch.countDown();
                        yield null;
                    }
                    case "isClosed" -> closed.get();
                    case "toString" -> "TestConnection";
                    default -> defaultValue(method.getReturnType());
                });
        }

        private Statement statement() {
            return (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("execute")) {
                        String sql = (String) args[0];
                        if (sql.contains("wal_checkpoint")) {
                            checkpointAttempted.set(true);
                            if (failCheckpoint) {
                                throw new SQLException("checkpoint failure");
                            }
                        }
                        return false;
                    }
                    if (method.getName().equals("executeUpdate")) {
                        return 0;
                    }
                    if (method.getName().equals("toString")) {
                        return "TestStatement";
                    }
                    return defaultValue(method.getReturnType());
                });
        }

        private static Object defaultValue(Class<?> type) {
            if (!type.isPrimitive() || type == void.class) {
                return null;
            }
            if (type == boolean.class) {
                return false;
            }
            if (type == char.class) {
                return '\0';
            }
            if (type == byte.class) {
                return (byte) 0;
            }
            if (type == short.class) {
                return (short) 0;
            }
            if (type == int.class) {
                return 0;
            }
            if (type == long.class) {
                return 0L;
            }
            if (type == float.class) {
                return 0f;
            }
            return 0d;
        }
    }
}
