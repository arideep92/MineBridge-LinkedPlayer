package com.minebridge.linkedplayer.storage;

import org.sqlite.SQLiteConfig;

import java.io.Closeable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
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
    private final AtomicReference<CompletableFuture<Void>> asyncShutdownCompletion =
        new AtomicReference<>();
    private final AtomicReference<Throwable> poisoned = new AtomicReference<>();
    // Guarded by admissionGate. Once shutdown classification has run under the
    // gate, no WriterTask may transition NEW -> RUNNING (see WriterTask.run()).
    private boolean taskClassificationComplete;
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
        this(databasePath, 5000);
    }

    public DatabaseManager(Path databasePath, int busyTimeoutMillis) {
        this(databasePath, busyTimeoutMillis, Executors.newSingleThreadExecutor(runnable ->
            Thread.ofPlatform().name("minebridge-linkedplayer-db").daemon(true).unstarted(runnable)),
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
            // SQLite IMMEDIATE-mode BEGIN may fail with BUSY/LOCKED before a
            // transaction exists, but some JDBC drivers leave their local
            // auto-commit flag changed despite the failed BEGIN. Replace the
            // connection before accepting another operation.
            if (isSqliteBusyOrLocked(failure)) {
                recoverConnectionAfterBusyBegin(db, failure);
            } else {
                poison(failure);
            }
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

    private static boolean isSqliteBusyOrLocked(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.sqlite.SQLiteException sqliteFailure) {
                int primaryCode = sqliteFailure.getResultCode().code & 0xff;
                return primaryCode == 5 || primaryCode == 6;
            }
            if (cause instanceof SQLException sqlFailure) {
                int primaryCode = sqlFailure.getErrorCode() & 0xff;
                if (primaryCode == 5 || primaryCode == 6) {
                    return true;
                }
            }
        }
        return false;
    }

    private void recoverConnectionAfterBusyBegin(Connection failedConnection, Throwable failure) {
        try {
            failedConnection.close();
        } catch (Throwable closeFailure) {
            failure.addSuppressed(closeFailure);
            poison(failure);
            return;
        }
        connection = null;
        try {
            Connection replacement = connectionFactory.open(databasePath, busyTimeoutMillis);
            try (Statement statement = replacement.createStatement()) {
                statement.execute("PRAGMA busy_timeout=" + busyTimeoutMillis);
            } catch (Throwable setupFailure) {
                try {
                    replacement.close();
                } catch (Throwable closeFailure) {
                    setupFailure.addSuppressed(closeFailure);
                }
                throw setupFailure;
            }
            connection = replacement;
        } catch (Throwable reopenFailure) {
            failure.addSuppressed(reopenFailure);
            poison(failure);
        }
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

    private static final int CURRENT_SCHEMA_VERSION = 3;

    private static final String LINK_ATTEMPT_V3_DDL = """
        CREATE TABLE %s (
            attempt_id TEXT PRIMARY KEY,
            initiator_discord_id TEXT,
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
            confirmation_expires_at INTEGER,
            code_entry_failures INTEGER NOT NULL DEFAULT 0
        )
        """;

    private static void executeSchema(Connection db) throws SQLException {
        boolean previousAutoCommit = db.getAutoCommit();
        if (previousAutoCommit) {
            db.setAutoCommit(false);
        }
        try (Statement statement = db.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            int userVersion;
            try (var rs = statement.executeQuery("PRAGMA user_version")) {
                userVersion = (rs != null && rs.next()) ? rs.getInt(1) : 0;
            }
            if (userVersion > CURRENT_SCHEMA_VERSION) {
                throw new SQLException(
                    "Unsupported future database schema version: " + userVersion
                        + " (max supported: " + CURRENT_SCHEMA_VERSION + ")");
            }
            if (userVersion < 1) {
                statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS permanent_links (
                        discord_snowflake TEXT PRIMARY KEY,
                        minecraft_uuid TEXT NOT NULL UNIQUE,
                        linked_at INTEGER NOT NULL
                    )
                    """);
                statement.executeUpdate(LINK_ATTEMPT_V3_DDL.formatted("IF NOT EXISTS link_attempt"));
                statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS confirmation_audit (
                        attempt_id TEXT PRIMARY KEY,
                        discord_snowflake TEXT NOT NULL,
                        minecraft_uuid TEXT NOT NULL,
                        confirmed_at INTEGER NOT NULL
                    )
                    """);
            } else {
                for (String requiredTable : new String[] {
                    "permanent_links", "link_attempt", "confirmation_audit"
                }) {
                    if (!tableExists(statement, requiredTable)) {
                        throw new SQLException(
                            "Database schema version " + userVersion
                                + " is missing required table: " + requiredTable);
                    }
                }
                if (userVersion < 3) {
                    // v2 -> v3: rebuild link_attempt so initiator_discord_id can be
                    // NULL for Minecraft-initiated attempts and code_entry_failures
                    // exists. All rows (links are in permanent_links; attempts keep
                    // their state/digests) are copied inside this transaction, so a
                    // failure rolls the whole migration back.
                    statement.executeUpdate(LINK_ATTEMPT_V3_DDL.formatted("link_attempt_v3"));
                    statement.executeUpdate("""
                        INSERT INTO link_attempt_v3 (
                            attempt_id, initiator_discord_id, minecraft_uuid,
                            player_name, code_digest, state, created_at,
                            code_expires_at, claim_time, confirmation_expires_at
                        )
                        SELECT attempt_id, initiator_discord_id, minecraft_uuid,
                            player_name, code_digest, state, created_at,
                            code_expires_at, claim_time, confirmation_expires_at
                        FROM link_attempt
                        """);
                    statement.executeUpdate("DROP TABLE link_attempt");
                    statement.executeUpdate(
                        "ALTER TABLE link_attempt_v3 RENAME TO link_attempt");
                }
            }
            if (userVersion < 2 || !tableExists(statement, "unlink_audit")) {
                statement.executeUpdate("""
                    CREATE TABLE unlink_audit (
                        audit_id TEXT PRIMARY KEY,
                        discord_snowflake TEXT NOT NULL,
                        minecraft_uuid TEXT NOT NULL,
                        actor_type TEXT NOT NULL,
                        actor_id TEXT,
                        unlinked_at INTEGER NOT NULL,
                        reason TEXT
                    )
                    """);
            }
            // Schema v3 additions (idempotent repair on every startup).
            statement.executeUpdate("""
                CREATE TABLE IF NOT EXISTS audit_log (
                    audit_id TEXT PRIMARY KEY,
                    event_type TEXT NOT NULL,
                    result TEXT NOT NULL,
                    discord_snowflake TEXT,
                    minecraft_uuid TEXT,
                    actor_type TEXT NOT NULL,
                    actor_id TEXT,
                    detail TEXT,
                    created_at INTEGER NOT NULL
                )
                """);
            statement.executeUpdate("""
                CREATE TABLE IF NOT EXISTS synced_bans (
                    discord_snowflake TEXT NOT NULL,
                    minecraft_uuid TEXT NOT NULL,
                    guild_id TEXT NOT NULL,
                    reason TEXT,
                    source TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    removed_at INTEGER,
                    PRIMARY KEY (discord_snowflake, minecraft_uuid, guild_id)
                )
                """);
            // Non-destructive repair: recreate any missing required indexes
            // without touching tables or data.
            statement.executeUpdate("""
                CREATE UNIQUE INDEX IF NOT EXISTS one_active_attempt_per_discord
                ON link_attempt(initiator_discord_id)
                WHERE initiator_discord_id IS NOT NULL
                  AND state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
                """);
            statement.executeUpdate("""
                CREATE UNIQUE INDEX IF NOT EXISTS one_active_attempt_per_minecraft
                ON link_attempt(minecraft_uuid)
                WHERE minecraft_uuid IS NOT NULL
                  AND state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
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
                CREATE INDEX IF NOT EXISTS audit_log_created_idx
                ON audit_log(created_at)
                """);
            if (userVersion != CURRENT_SCHEMA_VERSION) {
                statement.execute("PRAGMA user_version = " + CURRENT_SCHEMA_VERSION);
            }
            if (previousAutoCommit) {
                db.commit();
            }
        } catch (Throwable failure) {
            if (previousAutoCommit) {
                try {
                    db.rollback();
                } catch (Throwable rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
            }
            if (failure instanceof SQLException sqlException) {
                throw sqlException;
            }
            if (failure instanceof Error error) {
                throw error;
            }
            throw new SQLException("Schema migration failed", failure);
        } finally {
            if (previousAutoCommit) {
                db.setAutoCommit(previousAutoCommit);
            }
        }
    }

    private static boolean tableExists(Statement statement, String tableName) throws SQLException {
        try (var rs = statement.executeQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '" + tableName + "'")) {
            return rs == null || rs.next();
        }
    }

    private void initiateShutdown() {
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
    }

    public synchronized void shutdown() {
        initiateShutdown();
        awaitShutdown();
    }

    /**
     * Stops accepting work immediately and waits for writer cleanup on a daemon
     * thread, so plugin lifecycle callbacks never wait on database operations.
     */
    public CompletableFuture<Void> shutdownAsync() {
        CompletableFuture<Void> existing = asyncShutdownCompletion.get();
        if (existing != null) {
            return existing;
        }
        CompletableFuture<Void> completion = new CompletableFuture<>();
        if (!asyncShutdownCompletion.compareAndSet(null, completion)) {
            return asyncShutdownCompletion.get();
        }
        initiateShutdown();
        Thread waiter = Thread.ofPlatform().daemon(true)
            .name("minebridge-linkedplayer-db-shutdown")
            .unstarted(() -> {
                try {
                    awaitShutdown();
                    Throwable failure = cleanupFailure();
                    if (failure == null) {
                        completion.complete(null);
                    } else {
                        completion.completeExceptionally(failure);
                    }
                } catch (Throwable failure) {
                    recordCleanupFailure(failure);
                    completion.completeExceptionally(failure);
                }
            });
        try {
            waiter.start();
        } catch (RuntimeException startFailure) {
            recordCleanupFailure(startFailure);
            completion.completeExceptionally(startFailure);
        }
        return completion;
    }

    private synchronized void awaitShutdown() {
        long startedAt = System.nanoTime();
        long gracefulDeadline = startedAt + gracefulShutdownNanos;
        long finalDeadline = gracefulDeadline + forcedShutdownNanos;
        boolean terminationReached = awaitUntil(gracefulDeadline);

        if (!terminationReached) {
            Thread thread = writerThread;
            if (thread != null) {
                thread.interrupt();
            }
            terminationReached = awaitUntil(finalDeadline);
        }

        if (!terminationReached) {
            classifyAcceptedTasks();
            recordCleanupFailure(new IllegalStateException(
                "Database writer did not terminate before the shutdown deadline; "
                    + "queued operation outcomes are cancelled, running operation "
                    + "outcomes are indeterminate and may commit if the operation "
                    + "eventually finishes, and the connection was not closed by "
                    + "shutdown; the queued close sentinel will close it only if "
                    + "the writer thread eventually exits"));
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

    /**
     * Atomically classifies every accepted task under the admission gate, the
     * same gate {@link WriterTask#run()} must hold to transition NEW -&gt; RUNNING.
     * After this method returns, no queued task can start: classification has
     * either cancelled every NEW task (so its CAS in {@code run()} must fail)
     * or completes it as cancelled in {@code run()} itself via
     * {@code taskClassificationComplete}. Futures are completed after the gate
     * is released so dependent callbacks never run while the gate is held; the
     * state transitions themselves are decided atomically under the gate.
     */
    private void classifyAcceptedTasks() {
        List<WriterTask<?>> cancelled = new ArrayList<>();
        List<WriterTask<?>> indeterminate = new ArrayList<>();
        admissionGate.lock();
        try {
            taskClassificationComplete = true;
            for (WriterTask<?> task : acceptedTasks) {
                int state = task.state.get();
                if (state == WriterTask.NEW && !task.result.isDone()
                    && task.state.compareAndSet(WriterTask.NEW, WriterTask.CANCELLED)) {
                    cancelled.add(task);
                } else if (state == WriterTask.RUNNING && !task.result.isDone()) {
                    indeterminate.add(task);
                }
            }
            acceptedTasks.removeAll(cancelled);
            acceptedTasks.removeAll(indeterminate);
        } finally {
            admissionGate.unlock();
        }
        for (WriterTask<?> task : cancelled) {
            task.result.completeExceptionally(new OperationCancelledException(
                "Writer operation had not started when shutdown classified accepted tasks"));
        }
        for (WriterTask<?> task : indeterminate) {
            task.result.completeExceptionally(new OperationIndeterminateException(
                "Writer operation was still running at the shutdown deadline; its "
                    + "outcome is indeterminate and it may commit if it eventually finishes"));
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
            // The NEW -> RUNNING transition is taken under admissionGate, the
            // same gate shutdown classification holds while cancelling NEW
            // tasks. The two are therefore mutually exclusive: a task either
            // starts (and is classified RUNNING/indeterminate if it overruns)
            // or is cancelled first and never executes.
            boolean classifiedCancelled = false;
            admissionGate.lock();
            try {
                if (taskClassificationComplete
                    && state.compareAndSet(NEW, CANCELLED)) {
                    classifiedCancelled = true;
                    acceptedTasks.remove(this);
                } else if (!state.compareAndSet(NEW, RUNNING)) {
                    // Caller-cancelled or shutdown-classified: never execute.
                    acceptedTasks.remove(this);
                    return;
                }
            } finally {
                admissionGate.unlock();
            }
            if (classifiedCancelled) {
                result.completeExceptionally(new OperationCancelledException(
                    "Writer operation had not started when shutdown classified accepted tasks"));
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
