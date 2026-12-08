package com.minebridge.linkedplayer.storage;

import org.sqlite.SQLiteConfig;

import java.io.Closeable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.locks.ReentrantLock;

public final class DatabaseManager implements Closeable {
    private final ReentrantLock admissionGate = new ReentrantLock();
    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private final AtomicReference<Throwable> cleanupFailure = new AtomicReference<>();
    private final Set<WriterTask<?>> acceptedTasks = new CopyOnWriteArraySet<>();
    private final AtomicBoolean closeSentinelRan = new AtomicBoolean();
    private final Path databasePath;
    private final ExecutorService writerExecutor;
    private final int busyTimeoutMillis;
    private volatile Connection connection;
    private volatile Thread writerThread;
    private final CleanupActions cleanupActions;

    public DatabaseManager(Path databasePath) {
        this(databasePath, 5000, Executors.newSingleThreadExecutor(runnable ->
            Thread.ofPlatform().name("minebridge-linkedplayer-db").unstarted(runnable)));
    }

    DatabaseManager(Path databasePath, int busyTimeoutMillis, ExecutorService writerExecutor) {
        this(databasePath, busyTimeoutMillis, writerExecutor, null);
    }

    DatabaseManager(
        Path databasePath,
        int busyTimeoutMillis,
        ExecutorService writerExecutor,
        CleanupActions cleanupActions) {
        this.databasePath = databasePath;
        this.busyTimeoutMillis = busyTimeoutMillis;
        this.writerExecutor = writerExecutor;
        this.cleanupActions = cleanupActions;
    }

    public void initialize() throws Exception {
        admissionGate.lock();
        try {
            if (!accepting.get()) {
                throw new IllegalStateException("Database admission is closed");
            }
            CompletableFuture<Void> initialized = new CompletableFuture<>();
            writerExecutor.execute(() -> {
                writerThread = Thread.currentThread();
                try {
                    Files.createDirectories(databasePath.toAbsolutePath().getParent());
                    SQLiteConfig config = new SQLiteConfig();
                    config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
                    config.setJournalMode(SQLiteConfig.JournalMode.WAL);
                    config.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
                    config.setBusyTimeout(busyTimeoutMillis);
                    config.enforceForeignKeys(true);

                    connection = DriverManager.getConnection(
                        "jdbc:sqlite:" + databasePath.toAbsolutePath(),
                        config.toProperties());

                    try (Statement statement = connection.createStatement()) {
                        statement.execute("PRAGMA busy_timeout=" + busyTimeoutMillis);
                    }
                    executeSchema(connection);
                    initialized.complete(null);
                } catch (Throwable failure) {
                    initialized.completeExceptionally(failure);
                }
            });
            initialized.join();
        } finally {
            admissionGate.unlock();
        }
    }

    public <T> CompletableFuture<T> submit(Callable<T> operation) {
        if (operation == null) {
            return CompletableFuture.failedFuture(new NullPointerException("operation"));
        }

        CompletableFuture<T> result = new CompletableFuture<>();
        admissionGate.lock();
        try {
            if (!accepting.get()) {
                result.completeExceptionally(
                    new IllegalStateException("Database is closing"));
                return result;
            }

            try {
                WriterTask<T> task = new WriterTask<>(operation, result);
                acceptedTasks.add(task);
                writerExecutor.execute(task);
            } catch (RejectedExecutionException failure) {
                acceptedTasks.removeIf(task -> task instanceof WriterTask
                    && ((WriterTask<?>) task).result == result);
                result.completeExceptionally(
                    new IllegalStateException("Database writer rejected operation", failure));
            } catch (RuntimeException failure) {
                acceptedTasks.removeIf(task -> task instanceof WriterTask
                    && ((WriterTask<?>) task).result == result);
                result.completeExceptionally(failure);
            }
        } finally {
            admissionGate.unlock();
        }
        return result;
    }

    public <T> CompletableFuture<T> inWriteTransaction(
        CheckedFunction<Connection, T> operation) {
        return submit(() -> withTransaction(operation));
    }

    public <T> T withTransaction(CheckedFunction<Connection, T> operation) throws Exception {
        if (Thread.currentThread() != writerThread) {
            throw new IllegalStateException(
                "SQLite connection may only be accessed by the database writer thread");
        }
        Connection db = connection;
        if (db == null) {
            throw new IllegalStateException("Database is not initialized");
        }

        db.setAutoCommit(false);
        try {
            T value = operation.apply(db);
            db.commit();
            return value;
        } catch (Throwable failure) {
            try {
                db.rollback();
            } catch (Throwable rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            if (failure instanceof Exception exception) {
                throw exception;
            }
            if (failure instanceof Error error) {
                throw error;
            }
            throw new Exception(failure);
        } finally {
            try {
                db.setAutoCommit(true);
            } catch (SQLException failure) {
                // Transaction result remains authoritative; connection cleanup state is recorded.
            }
        }
    }

    private static void executeSchema(Connection db) throws SQLException {
        try (Statement statement = db.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.executeUpdate("""
                CREATE TABLE IF NOT EXISTS permanent_links (
                    discord_snowflake TEXT PRIMARY KEY,
                    minecraft_uuid TEXT NOT NULL UNIQUE,
                    linked_at INTEGER NOT NULL
                )
                """);
            statement.executeUpdate("""
                CREATE TABLE IF NOT EXISTS link_attempt (
                    attempt_id TEXT PRIMARY KEY,
                    initiator_discord_id TEXT NOT NULL,
                    minecraft_uuid TEXT,
                    player_name TEXT,
                    code_digest BLOB NOT NULL UNIQUE,
                    state TEXT NOT NULL CHECK (
                        state IN (
                            'PENDING_CODE',
                            'AWAITING_DISCORD_CONFIRMATION',
                            'LINKED',
                            'CANCELLED',
                            'EXPIRED'
                        )
                    ),
                    created_at INTEGER NOT NULL,
                    code_expires_at INTEGER,
                    claim_time INTEGER,
                    confirmation_expires_at INTEGER
                )
                """);
            statement.executeUpdate("""
                CREATE UNIQUE INDEX IF NOT EXISTS one_active_attempt_per_discord
                ON link_attempt(initiator_discord_id)
                WHERE state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
                """);
            statement.executeUpdate("""
                CREATE TABLE IF NOT EXISTS confirmation_audit (
                    attempt_id TEXT PRIMARY KEY,
                    discord_snowflake TEXT NOT NULL,
                    minecraft_uuid TEXT NOT NULL,
                    confirmed_at INTEGER NOT NULL
                )
                """);
        }
    }

    public void shutdown() {
        admissionGate.lock();
        try {
            if (!accepting.compareAndSet(true, false)) {
                return;
            }

            try {
                writerExecutor.execute(() -> {
                    closeSentinelRan.set(true);
                    closeCheckpointAndConnection();
                });
            } catch (RejectedExecutionException failure) {
                cleanupFailure.compareAndSet(null, failure);
            }
            writerExecutor.shutdown();
        } finally {
            admissionGate.unlock();
        }

        boolean terminated = awaitTerminationWithin(writerExecutor, 5, TimeUnit.SECONDS);
        if (!terminated) {
            List<Runnable> cancelled = writerExecutor.shutdownNow();
            for (Runnable task : cancelled) {
                if (task instanceof AcceptedTask acceptedTask) {
                    acceptedTask.fail(new IllegalStateException(
                        "Database task cancelled during shutdown"));
                }
            }
            terminated = awaitTerminationWithin(writerExecutor, 2, TimeUnit.SECONDS);
        }

        if (!terminated) {
            cleanupFailure.compareAndSet(null,
                new IllegalStateException(
                    "Database writer did not terminate safely; "
                        + "connection was not closed underneath a running task"));
        }
        if (!closeSentinelRan.get()) {
            cleanupFailure.compareAndSet(null,
                new IllegalStateException(
                    "Database close sentinel did not execute; "
                        + "connection and WAL checkpoint remain unattempted"));
        }
    }

    private void closeCheckpointAndConnection() {
        Throwable checkpointFailure = null;
        Throwable closeFailure = null;

        if (cleanupActions != null) {
            try {
                cleanupActions.checkpoint();
            } catch (Throwable failure) {
                checkpointFailure = failure;
            }
            try {
                cleanupActions.close();
            } catch (Throwable failure) {
                closeFailure = failure;
            }
        } else {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            } catch (Throwable failure) {
                checkpointFailure = failure;
            }

            try {
                connection.close();
            } catch (Throwable failure) {
                closeFailure = failure;
            }
        }

        recordCleanupFailures(checkpointFailure, closeFailure);
    }

    private void recordCleanupFailures(
        Throwable checkpointFailure, Throwable closeFailure) {
        Throwable primary = checkpointFailure != null
            ? checkpointFailure : closeFailure;
        if (checkpointFailure != null && closeFailure != null) {
            checkpointFailure.addSuppressed(closeFailure);
        }
        if (primary != null) {
            cleanupFailure.compareAndSet(null, primary);
        }
    }

    public Throwable cleanupFailure() {
        return cleanupFailure.get();
    }

    public static boolean awaitTerminationWithin(
        ExecutorService executor, long timeout, TimeUnit unit) {
        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        boolean interrupted = false;

        try {
            while (true) {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0) {
                    return executor.isTerminated();
                }
                try {
                    if (executor.awaitTermination(
                        remaining, TimeUnit.NANOSECONDS)) {
                        return true;
                    }
                } catch (InterruptedException expected) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void close() {
        shutdown();
    }

    @FunctionalInterface
    public interface CheckedFunction<T, R> {
        R apply(T value) throws Exception;
    }

    interface AcceptedTask {
        void fail(Throwable failure);
    }

    interface CleanupActions {
        void checkpoint() throws Exception;
        void close() throws Exception;
    }

    private final class WriterTask<T> implements Runnable, AcceptedTask {
        private final Callable<T> operation;
        private final CompletableFuture<T> result;

        private WriterTask(Callable<T> operation, CompletableFuture<T> result) {
            this.operation = operation;
            this.result = result;
        }

        @Override
        public void run() {
            try {
                T value = operation.call();
                result.complete(value);
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            } finally {
                acceptedTasks.remove(this);
            }
        }

        @Override
        public void fail(Throwable failure) {
            result.completeExceptionally(failure);
            acceptedTasks.remove(this);
        }
    }
}
