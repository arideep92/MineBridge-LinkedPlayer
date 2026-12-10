package com.minebridge.linkedplayer.storage;

import org.sqlite.SQLiteConfig;

import java.io.Closeable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

public final class DatabaseManager implements Closeable {
    private final ReentrantLock admissionGate = new ReentrantLock();
    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private final AtomicReference<Throwable> cleanupFailure = new AtomicReference<>();
    private final Set<WriterTask<?>> acceptedTasks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closeSentinelRan = new AtomicBoolean();
    private final AtomicBoolean initializationStarted = new AtomicBoolean();
    private final AtomicReference<Throwable> poisoned = new AtomicReference<>();
    private final Path databasePath;
    private final ExecutorService writerExecutor;
    private final int busyTimeoutMillis;
    private volatile Connection connection;
    private volatile Thread writerThread;
    private final CleanupActions cleanupActions;
    private final ConnectionFactory connectionFactory;
    private final long gracefulShutdownNanos;
    private final long forcedShutdownNanos;

    public DatabaseManager(Path databasePath) {
        this(databasePath, 5000, Executors.newSingleThreadExecutor(runnable ->
            Thread.ofPlatform().name("minebridge-linkedplayer-db").unstarted(runnable)),
            null, null, TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(2));
    }

    DatabaseManager(Path databasePath, int busyTimeoutMillis, ExecutorService writerExecutor) {
        this(databasePath, busyTimeoutMillis, writerExecutor, null, null,
            TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(2));
    }

    DatabaseManager(
        Path databasePath,
        int busyTimeoutMillis,
        ExecutorService writerExecutor,
        CleanupActions cleanupActions) {
        this(databasePath, busyTimeoutMillis, writerExecutor, cleanupActions, null,
            TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(2));
    }

    DatabaseManager(
        Path databasePath,
        int busyTimeoutMillis,
        ExecutorService writerExecutor,
        CleanupActions cleanupActions,
        ConnectionFactory connectionFactory,
        long gracefulShutdownNanos,
        long forcedShutdownNanos) {
        this.databasePath = databasePath;
        this.busyTimeoutMillis = busyTimeoutMillis;
        this.writerExecutor = writerExecutor;
        this.cleanupActions = cleanupActions;
        this.connectionFactory = connectionFactory == null
            ? this::openSqliteConnection : connectionFactory;
        this.gracefulShutdownNanos = gracefulShutdownNanos;
        this.forcedShutdownNanos = forcedShutdownNanos;
    }

    public void initialize() throws Exception {
        admissionGate.lock();
        try {
            if (!accepting.get()) {
                throw new IllegalStateException("Database admission is closed");
            }
            if (!initializationStarted.compareAndSet(false, true)) {
                throw new IllegalStateException("Database initialization was already attempted");
            }
            CompletableFuture<Void> initialized = new CompletableFuture<>();
            writerExecutor.execute(() -> {
                writerThread = Thread.currentThread();
                try {
                    Files.createDirectories(databasePath.toAbsolutePath().getParent());
                    connection = connectionFactory.open(databasePath, busyTimeoutMillis);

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

    private Connection openSqliteConnection(Path path, int busyTimeout) throws Exception {
        SQLiteConfig config = new SQLiteConfig();
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        config.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
        config.setBusyTimeout(busyTimeout);
        config.enforceForeignKeys(true);
        return DriverManager.getConnection(
            "jdbc:sqlite:" + path.toAbsolutePath(), config.toProperties());
    }

    public <T> CompletableFuture<T> submit(Callable<T> operation) {
        if (operation == null) {
            return CompletableFuture.failedFuture(new NullPointerException("operation"));
        }

        WriterTask<T> task = new WriterTask<>(operation);
        CompletableFuture<T> result = task.result;
        admissionGate.lock();
        try {
            if (!accepting.get()) {
                result.completeExceptionally(
                    new IllegalStateException("Database is closing"));
                return result;
            }
            Throwable poison = poisoned.get();
            if (poison != null) {
                result.completeExceptionally(new DatabasePoisonedException(poison));
                return result;
            }

            try {
                acceptedTasks.add(task);
                writerExecutor.execute(task);
            } catch (RejectedExecutionException failure) {
                acceptedTasks.remove(task);
                result.completeExceptionally(
                    new IllegalStateException("Database writer rejected operation", failure));
            } catch (RuntimeException failure) {
                acceptedTasks.remove(task);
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
        Throwable poison = poisoned.get();
        if (poison != null) {
            throw new DatabasePoisonedException(poison);
        }

        try {
            db.setAutoCommit(false);
        } catch (Throwable failure) {
            poison(failure);
            throwAsException(failure);
        }

        T value = null;
        Throwable failure = null;
        boolean transactionResolved = false;
        try {
            value = operation.apply(db);
            db.commit();
            transactionResolved = true;
        } catch (Throwable operationFailure) {
            failure = operationFailure;
            try {
                db.rollback();
                transactionResolved = true;
            } catch (Throwable rollbackFailure) {
                poison(rollbackFailure);
                operationFailure.addSuppressed(rollbackFailure);
            }
        }

        if (transactionResolved) {
            try {
                db.setAutoCommit(true);
            } catch (Throwable resetFailure) {
                poison(resetFailure);
                if (failure == null) {
                    failure = resetFailure;
                } else {
                    failure.addSuppressed(resetFailure);
                }
            }
        }

        if (failure != null) {
            throwAsException(failure);
        }
        return value;
    }

    private void poison(Throwable cause) {
        poisoned.compareAndSet(null, cause);
    }

    private static void throwAsException(Throwable failure) throws Exception {
        if (failure instanceof Exception exception) {
            throw exception;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new Exception(failure);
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
                    code_digest BLOB NOT NULL UNIQUE CHECK (length(code_digest) = 32),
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
                CREATE UNIQUE INDEX IF NOT EXISTS one_active_claim_per_minecraft_uuid
                ON link_attempt(minecraft_uuid)
                WHERE state = 'AWAITING_DISCORD_CONFIRMATION'
                  AND minecraft_uuid IS NOT NULL
                """);
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS pending_code_expiry
                ON link_attempt(code_expires_at)
                WHERE state = 'PENDING_CODE'
                """);
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS confirmation_expiry
                ON link_attempt(confirmation_expires_at)
                WHERE state = 'AWAITING_DISCORD_CONFIRMATION'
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

    public synchronized void shutdown() {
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
                recordCleanupFailure(failure);
            }
            writerExecutor.shutdown();
        } finally {
            admissionGate.unlock();
        }

        long startedAt = System.nanoTime();
        long gracefulDeadline = startedAt + gracefulShutdownNanos;
        long finalDeadline = gracefulDeadline + forcedShutdownNanos;
        boolean terminationReached = awaitUntil(gracefulDeadline);

        if (!terminationReached) {
            cancelNotStartedTasks();
            Thread thread = writerThread;
            if (thread != null) {
                thread.interrupt();
            }
            terminationReached = awaitUntil(finalDeadline);
        }

        if (!terminationReached) {
            markRunningTasksIndeterminate();
            recordCleanupFailure(new IllegalStateException(
                "Database writer did not terminate before the shutdown deadline; "
                    + "outstanding operation outcomes are indeterminate and the "
                    + "connection was not closed"));
        }
        if (!closeSentinelRan.get()) {
            recordCleanupFailure(new IllegalStateException(
                "Database close sentinel did not execute before the shutdown deadline; "
                    + "connection remained open at return"));
        }
        if (shutdownInterrupted.getAndSet(false)) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean awaitUntil(long deadlineNanos) {
        boolean interrupted = false;
        try {
            while (!writerExecutor.isTerminated()) {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0) {
                    return writerExecutor.isTerminated();
                }
                try {
                    if (writerExecutor.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                        return true;
                    }
                } catch (InterruptedException expected) {
                    interrupted = true;
                }
            }
            return true;
        } finally {
            if (interrupted) {
                shutdownInterrupted.set(true);
            }
        }
    }

    private final AtomicBoolean shutdownInterrupted = new AtomicBoolean();

    private void cancelNotStartedTasks() {
        for (WriterTask<?> task : acceptedTasks) {
            task.cancelIfNotStarted();
        }
    }

    private void markRunningTasksIndeterminate() {
        for (WriterTask<?> task : acceptedTasks) {
            task.markIndeterminate();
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
            Connection db = connection;
            if (db != null) {
                try (Statement statement = db.createStatement()) {
                    statement.execute("PRAGMA wal_checkpoint(TRUNCATE)");
                } catch (Throwable failure) {
                    checkpointFailure = failure;
                }
            }

            if (db != null) {
                try {
                    db.close();
                } catch (Throwable failure) {
                    closeFailure = failure;
                }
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
            recordCleanupFailure(primary);
        }
    }

    private void recordCleanupFailure(Throwable failure) {
        while (true) {
            Throwable existing = cleanupFailure.get();
            if (existing == null) {
                if (cleanupFailure.compareAndSet(null, failure)) {
                    return;
                }
            } else {
                if (existing != failure) {
                    existing.addSuppressed(failure);
                }
                return;
            }
        }
    }

    public Throwable cleanupFailure() {
        return cleanupFailure.get();
    }

    public boolean isPoisoned() {
        return poisoned.get() != null;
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

    interface CleanupActions {
        void checkpoint() throws Exception;
        void close() throws Exception;
    }

    @FunctionalInterface
    interface ConnectionFactory {
        Connection open(Path path, int busyTimeoutMillis) throws Exception;
    }

    private final class WriterTask<T> implements Runnable {
        private static final int NEW = 0;
        private static final int RUNNING = 1;
        private static final int CANCELLED = 2;
        private static final int DONE = 3;

        private final Callable<T> operation;
        private final WriterFuture<T> result;
        private final java.util.concurrent.atomic.AtomicInteger state =
            new java.util.concurrent.atomic.AtomicInteger(NEW);

        private WriterTask(Callable<T> operation) {
            this.operation = operation;
            this.result = new WriterFuture<>(this);
        }

        @Override
        public void run() {
            if (result.isDone() && state.compareAndSet(NEW, CANCELLED)) {
                acceptedTasks.remove(this);
                return;
            }
            if (!state.compareAndSet(NEW, RUNNING)) {
                acceptedTasks.remove(this);
                return;
            }
            try {
                T value = operation.call();
                result.complete(value);
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            } finally {
                state.set(DONE);
                acceptedTasks.remove(this);
            }
        }

        private void cancelIfNotStarted() {
            if (result.isDone()) {
                return;
            }
            if (state.compareAndSet(NEW, CANCELLED)) {
                result.completeExceptionally(new OperationCancelledException(
                    "Writer operation had not started when shutdown escalated"));
            }
        }

        private void markIndeterminate() {
            if (state.get() == RUNNING && !result.isDone()) {
                result.completeExceptionally(new OperationIndeterminateException(
                    "Writer operation was still running at the shutdown deadline"));
            }
        }

        private boolean cancelBeforeStart() {
            if (!state.compareAndSet(NEW, CANCELLED)) {
                return false;
            }
            acceptedTasks.remove(this);
            return result.cancelBeforeStart();
        }
    }

    private final class WriterFuture<T> extends CompletableFuture<T> {
        private final WriterTask<T> task;

        private WriterFuture(WriterTask<T> task) {
            this.task = task;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return task.cancelBeforeStart();
        }

        private boolean cancelBeforeStart() {
            return super.cancel(false);
        }
    }

    public static final class OperationIndeterminateException extends Exception {
        public OperationIndeterminateException(String message) {
            super(message);
        }
    }

    public static final class OperationCancelledException extends Exception {
        public OperationCancelledException(String message) {
            super(message);
        }
    }

    public static final class DatabasePoisonedException extends Exception {
        public DatabasePoisonedException(Throwable cause) {
            super("Database connection is poisoned and cannot be reused", cause);
        }
    }
}
