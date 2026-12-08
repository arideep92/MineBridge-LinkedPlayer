package com.minebridge.linkedplayer.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
            try (PreparedStatement statement = connection.prepareStatement("""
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

        assertThrows(RuntimeException.class, () ->
            db.inWriteTransaction(connection -> {
                try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO permanent_links
                    (discord_snowflake, minecraft_uuid, linked_at)
                    VALUES (?, ?, ?)
                    """)) {
                    statement.setString(1, "discord-2");
                    statement.setString(2, "uuid-2");
                    statement.setLong(3, 100);
                    statement.executeUpdate();
                }
                throw new SQLExceptionForTest("rollback");
            }).join());

        db.inWriteTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT count(*) FROM permanent_links");
                 ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }).thenAccept(count -> assertEquals(1, count)).join();
        db.shutdown();
    }

    @Test
    void uniqueDiscordAndMinecraftConstraintsRollback() throws Exception {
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

        assertThrows(RuntimeException.class,
            () -> db.inWriteTransaction(connection -> {
                connection.prepareStatement("""
                    INSERT INTO permanent_links
                    (discord_snowflake, minecraft_uuid, linked_at)
                    VALUES ('d1', 'u2', 2)
                    """).execute();
                return null;
            }).join());

        assertThrows(RuntimeException.class,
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
    void concurrentSubmissionsAndShutdownAdmissionAreRaceSafe() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("race.db"));
        db.initialize();

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Integer> accepted = db.submit(() -> {
            started.countDown();
            release.await();
            return 42;
        });

        assertTrue(started.await(1, TimeUnit.SECONDS));
        Thread shutdown = new Thread(db::shutdown);
        shutdown.start();
        release.countDown();

        assertEquals(42, accepted.join());
        shutdown.join(1000);
        assertTrue(db.submit(() -> 1).isCompletedExceptionally());
    }

    @Test
    void executorRejectionCompletesFutureExceptionally() throws Exception {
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
    void gracefulShutdownRunsCloseSentinel() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("graceful.db"));
        db.initialize();
        db.shutdown();
        assertEquals(1, db.submit(() -> 1).handle((v, f) -> 1).join());
    }

    @Test
    void interruptedShutdownDoesNotCloseUnderRunningTask() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        DatabaseManager db = new DatabaseManager(
            tempDir.resolve("interrupted.db"), 5000, executor);
        db.initialize();

        CountDownLatch started = new CountDownLatch(1);
        db.submit(() -> {
            started.countDown();
            Thread.sleep(7000);
            return 1;
        });
        assertTrue(started.await(1, TimeUnit.SECONDS));
        db.shutdown();
        assertNotNull(db.cleanupFailure());
    }

    @Test
    void checkpointFailureStillAttemptsClose() {
        AtomicBoolean checkpointCalled = new AtomicBoolean();
        AtomicBoolean closeCalled = new AtomicBoolean();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        DatabaseManager db = new DatabaseManager(
            tempDir.resolve("cleanup.db"), 5000, executor,
            new DatabaseManager.CleanupActions() {
                @Override
                public void checkpoint() throws Exception {
                    checkpointCalled.set(true);
                    throw new java.io.IOException("checkpoint failed");
                }

                @Override
                public void close() throws Exception {
                    closeCalled.set(true);
                    throw new java.io.IOException("close failed");
                }
            });

        db.shutdown();
        assertTrue(checkpointCalled.get());
        assertTrue(closeCalled.get());
        assertNotNull(db.cleanupFailure());
    }

    @Test
    void shutdownRecordsCloseSentinelNeverExecuting() throws Exception {
        ExecutorService stopped = Executors.newSingleThreadExecutor();
        stopped.shutdown();
        DatabaseManager db = new DatabaseManager(
            tempDir.resolve("no-sentinel.db"), 5000, stopped);
        db.shutdown();
        assertNotNull(db.cleanupFailure());
    }

    private static final class SQLExceptionForTest extends Exception {
        private SQLExceptionForTest(String message) {
            super(message);
        }
    }
}
