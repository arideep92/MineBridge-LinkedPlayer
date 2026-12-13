package com.minebridge.linkedplayer.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseManagerStressTest {
    @TempDir
    Path tempDir;

    @Test
    void multipleThreadsSubmittingWhileShutdownBeginsAllCompleteDeterministically() throws Exception {
        int submitters = 8;
        int tasksPerSubmitter = 25;
        ExecutorService writer = Executors.newSingleThreadExecutor();
        DatabaseManager manager = new DatabaseManager(
            tempDir.resolve("race.db"), 5000, writer, null, null,
            TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(2));
        manager.initialize();

        CyclicBarrier startBarrier = new CyclicBarrier(submitters + 1);
        ExecutorService callers = Executors.newFixedThreadPool(submitters + 1);
        List<CompletableFuture<Integer>> futures = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicInteger executedCount = new AtomicInteger();

        try {
            List<CompletableFuture<Void>> submitterFutures = new ArrayList<>();
            for (int t = 0; t < submitters; t++) {
                final int threadId = t;
                submitterFutures.add(CompletableFuture.runAsync(() -> {
                    try {
                        startBarrier.await(5, TimeUnit.SECONDS);
                        for (int i = 0; i < tasksPerSubmitter; i++) {
                            final int val = threadId * 1000 + i;
                            futures.add(manager.submit(() -> {
                                executedCount.incrementAndGet();
                                return val;
                            }));
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }, callers));
            }

            CompletableFuture<Void> shutdownFuture = CompletableFuture.runAsync(() -> {
                try {
                    startBarrier.await(5, TimeUnit.SECONDS);
                    manager.shutdown();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, callers);

            for (CompletableFuture<Void> submitterFuture : submitterFutures) {
                submitterFuture.get(10, TimeUnit.SECONDS);
            }
            shutdownFuture.get(10, TimeUnit.SECONDS);
            assertEquals(submitters * tasksPerSubmitter, futures.size());

            int succeeded = 0;
            int rejected = 0;
            for (CompletableFuture<Integer> future : futures) {
                try {
                    future.get(5, TimeUnit.SECONDS);
                    succeeded++;
                } catch (ExecutionException ex) {
                    assertInstanceOf(IllegalStateException.class, ex.getCause());
                    rejected++;
                }
            }
            assertEquals(succeeded, executedCount.get());
            assertEquals(submitters * tasksPerSubmitter, succeeded + rejected);
        } finally {
            callers.shutdownNow();
            manager.close();
        }
    }

    @Test
    void shutdownWithOneRunningAndSeveralQueuedTasksCompletesAllGracefully() throws Exception {
        ExecutorService writer = Executors.newSingleThreadExecutor();
        DatabaseManager manager = new DatabaseManager(
            tempDir.resolve("queued.db"), 5000, writer, null, null,
            TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(2));
        manager.initialize();

        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger executed = new AtomicInteger();

        try {
            CompletableFuture<String> running = manager.submit(() -> {
                firstStarted.countDown();
                releaseFirst.await();
                executed.incrementAndGet();
                return "first";
            });
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            List<CompletableFuture<Integer>> queued = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                final int idx = i;
                queued.add(manager.submit(() -> {
                    executed.incrementAndGet();
                    return idx;
                }));
            }

            ExecutorService shutdownCaller = Executors.newSingleThreadExecutor();
            try {
                CompletableFuture<Void> shutdownFuture = CompletableFuture.runAsync(manager::shutdown, shutdownCaller);
                releaseFirst.countDown();
                shutdownFuture.get(5, TimeUnit.SECONDS);

                assertEquals("first", running.get(5, TimeUnit.SECONDS));
                for (int i = 0; i < 5; i++) {
                    assertEquals(i, queued.get(i).get(5, TimeUnit.SECONDS));
                }
                assertEquals(6, executed.get());
            } finally {
                shutdownCaller.shutdownNow();
            }
        } finally {
            releaseFirst.countDown();
            manager.close();
        }
    }

    @Test
    void concurrentCloseAndShutdownCallsAreIdempotentAndSafe() throws Exception {
        ExecutorService writer = Executors.newSingleThreadExecutor();
        DatabaseManager manager = new DatabaseManager(
            tempDir.resolve("concurrent-close.db"), 5000, writer, null, null,
            TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(2));
        manager.initialize();

        int callersCount = 6;
        CyclicBarrier barrier = new CyclicBarrier(callersCount);
        ExecutorService callers = Executors.newFixedThreadPool(callersCount);
        try {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int i = 0; i < callersCount; i++) {
                final boolean useClose = (i % 2 == 0);
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        if (useClose) {
                            manager.close();
                        } else {
                            manager.shutdown();
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }, callers));
            }
            for (CompletableFuture<Void> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
            assertTrue(writer.isTerminated());
        } finally {
            callers.shutdownNow();
            manager.close();
        }
    }

    @Test
    void taskSubmittedAfterAdmissionClosesIsRejectedImmediately() throws Exception {
        ExecutorService writer = Executors.newSingleThreadExecutor();
        DatabaseManager manager = new DatabaseManager(
            tempDir.resolve("rejected-after-close.db"), 5000, writer, null, null,
            TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(2));
        manager.initialize();
        manager.shutdown();

        AtomicInteger executed = new AtomicInteger();
        CompletableFuture<String> rejected = manager.submit(() -> {
            executed.incrementAndGet();
            return "should-not-run";
        });

        ExecutionException ex = assertThrows(ExecutionException.class, () -> rejected.get(5, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, ex.getCause());
        assertEquals(0, executed.get());
    }

    @Test
    void executorTerminationTimeoutClassifiesRunningAndQueuedTasks() throws Exception {
        ExecutorService writer = Executors.newSingleThreadExecutor();
        DatabaseManager manager = new DatabaseManager(
            tempDir.resolve("timeout.db"), 5000, writer, null, null,
            TimeUnit.MILLISECONDS.toNanos(50), TimeUnit.MILLISECONDS.toNanos(50));
        manager.initialize();

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CompletableFuture<String> running = manager.submit(() -> {
                started.countDown();
                while (release.getCount() > 0) {
                    try {
                        release.await();
                    } catch (InterruptedException ignored) {
                        // Simulate an unresponsive task that ignores interrupt until released.
                    }
                }
                return "late";
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));

            CompletableFuture<String> queued = manager.submit(() -> "never");
            manager.shutdown();

            ExecutionException runningEx = assertThrows(ExecutionException.class, () -> running.get(5, TimeUnit.SECONDS));
            assertInstanceOf(DatabaseManager.OperationIndeterminateException.class, runningEx.getCause());

            ExecutionException queuedEx = assertThrows(ExecutionException.class, () -> queued.get(5, TimeUnit.SECONDS));
            assertInstanceOf(DatabaseManager.OperationCancelledException.class, queuedEx.getCause());
            assertNotNull(manager.cleanupFailure());
        } finally {
            release.countDown();
            writer.shutdown();
            writer.awaitTermination(5, TimeUnit.SECONDS);
            writer.shutdownNow();
        }
    }

    @Test
    void interruptedShutdownPreservesInterruptStatus() throws Exception {
        ExecutorService writer = Executors.newSingleThreadExecutor();
        DatabaseManager manager = new DatabaseManager(
            tempDir.resolve("interrupted.db"), 5000, writer, null, null,
            TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(2));
        manager.initialize();

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            manager.submit(() -> {
                started.countDown();
                release.await();
                return null;
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));

            Thread caller = Thread.currentThread();
            ExecutorService interrupter = Executors.newSingleThreadExecutor();
            try {
                interrupter.submit(() -> {
                    caller.interrupt();
                    release.countDown();
                });
                manager.shutdown();
                assertTrue(Thread.interrupted());
            } finally {
                Thread.interrupted();
                interrupter.shutdownNow();
            }
        } finally {
            release.countDown();
            manager.close();
        }
    }

    @Test
    void databaseCloseFailureIsRecordedInCleanupFailure() throws Exception {
        ExecutorService writer = Executors.newSingleThreadExecutor();
        DatabaseManager.CleanupActions failingCleanup = new DatabaseManager.CleanupActions() {
            @Override
            public void checkpoint() {
            }

            @Override
            public void close() throws Exception {
                throw new SQLException("injected close failure");
            }
        };
        java.util.concurrent.atomic.AtomicReference<java.sql.Connection> openedConnection =
            new java.util.concurrent.atomic.AtomicReference<>();
        DatabaseManager.ConnectionFactory trackingFactory = (path, busyTimeout) -> {
            org.sqlite.SQLiteConfig cfg = new org.sqlite.SQLiteConfig();
            cfg.setTransactionMode(org.sqlite.SQLiteConfig.TransactionMode.IMMEDIATE);
            cfg.setJournalMode(org.sqlite.SQLiteConfig.JournalMode.WAL);
            cfg.setSynchronous(org.sqlite.SQLiteConfig.SynchronousMode.NORMAL);
            cfg.setBusyTimeout(busyTimeout);
            cfg.enforceForeignKeys(true);
            java.sql.Connection conn = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:" + path.toAbsolutePath(), cfg.toProperties());
            openedConnection.set(conn);
            return conn;
        };
        DatabaseManager manager = new DatabaseManager(
            tempDir.resolve("close-fail.db"), 5000, writer, failingCleanup, trackingFactory,
            TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(2));
        try {
            manager.initialize();

            manager.shutdown();
            assertNotNull(manager.cleanupFailure());
            assertInstanceOf(SQLException.class, manager.cleanupFailure());
        } finally {
            java.sql.Connection conn = openedConnection.get();
            if (conn != null) {
                conn.close();
            }
        }
    }

    @Test
    void taskFailureDuringShutdownPropagatesToFutureWithoutBreakingCleanup() throws Exception {
        ExecutorService writer = Executors.newSingleThreadExecutor();
        DatabaseManager manager = new DatabaseManager(
            tempDir.resolve("task-fail-shutdown.db"), 5000, writer, null, null,
            TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(2));
        manager.initialize();

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CompletableFuture<Void> failing = manager.submit(() -> {
                started.countDown();
                release.await();
                throw new IllegalStateException("injected task failure");
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));

            ExecutorService shutdownCaller = Executors.newSingleThreadExecutor();
            try {
                CompletableFuture<Void> shutdownFuture = CompletableFuture.runAsync(manager::shutdown, shutdownCaller);
                release.countDown();
                shutdownFuture.get(5, TimeUnit.SECONDS);

                ExecutionException ex = assertThrows(ExecutionException.class, () -> failing.get(5, TimeUnit.SECONDS));
                assertInstanceOf(IllegalStateException.class, ex.getCause());
                assertEquals("injected task failure", ex.getCause().getMessage());
            } finally {
                shutdownCaller.shutdownNow();
            }
        } finally {
            release.countDown();
            manager.close();
        }
    }
}
