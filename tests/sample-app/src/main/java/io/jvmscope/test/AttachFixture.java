package io.jvmscope.test;

import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty("smoke.attach-dir")
public class AttachFixture {
    private final Path signals;
    private final String url = System.getenv("SMOKE_JDBC_URL");
    private final long lockId = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
    private Connection savedConnection;
    private PreparedStatement savedStatement;
    private Connection lockOwner;

    public AttachFixture(@Value("${smoke.attach-dir}") String signals) { this.signals = Path.of(signals); }

    private Connection open() throws SQLException {
        return DriverManager.getConnection(url, System.getenv("SMOKE_DB_USER"), System.getenv("SMOKE_DB_PASSWORD"));
    }

    @PostMapping("/fixture/prepare")
    public synchronized void prepare() throws SQLException {
        if (savedStatement == null) {
            savedConnection = open();
            String sessionId = url.startsWith("jdbc:mysql:") ? "connection_id()" : "pg_backend_pid()";
            savedStatement = savedConnection.prepareStatement("select ?, " + sessionId + " /* attach-reuse */");
        }
    }

    public record Result(int value, long databaseSession, int statementIdentity) {}

    @GetMapping("/attach/reuse/{value}")
    public synchronized Result reuse(@PathVariable int value) throws SQLException {
        savedStatement.setInt(1, value);
        try (var rows = savedStatement.executeQuery()) {
            if (!rows.next()) throw new SQLException("Expected one row");
            return new Result(rows.getInt(1), rows.getLong(2), System.identityHashCode(savedStatement));
        }
    }

    @PostMapping("/fixture/lock")
    public void lock() throws SQLException {
        lockOwner = open();
        awaitDatabaseLock(lockOwner);
    }

    private void awaitDatabaseLock(Connection connection) throws SQLException {
        boolean mysql = url.startsWith("jdbc:mysql:");
        String query = mysql ? "select get_lock(?,90)" : "select pg_advisory_lock(?)";
        try (var statement = connection.prepareStatement(query + " /* attach-inflight */")) {
            statement.setLong(1, lockId);
            statement.setQueryTimeout(90);
            try (var result = statement.executeQuery()) {
                if (!result.next() || (mysql && result.getInt(1) != 1)) throw new SQLException("Database lock timed out");
            }
        }
    }

    @GetMapping("/attach/inflight")
    public String inflight() throws SQLException {
        var thread = Thread.currentThread();
        var originalName = thread.getName();
        try (var blocked = open()) {
            thread.setName("fixture-blocked-sql");
            awaitDatabaseLock(blocked);
            return "completed";
        } finally {
            thread.setName(originalName);
        }
    }

    @GetMapping("/attach/crossing")
    public Result crossing() throws Exception {
        Files.createFile(signals.resolve("entered"));
        long start = System.nanoTime();
        while (!Files.exists(signals.resolve("release"))) {
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(90)) throw new IllegalStateException("Release timed out");
            Thread.sleep(20);
        }
        lockOwner.close();
        return reuse(101);
    }

    @PreDestroy
    public void close() throws SQLException {
        if (lockOwner != null) lockOwner.close();
        if (savedStatement != null) savedStatement.close();
        if (savedConnection != null) savedConnection.close();
    }
}
