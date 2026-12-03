package io.jvmscope.test;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.*;

@SpringBootApplication
@RestController
public class SampleApp {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    public static void main(String[] args) { SpringApplication.run(SampleApp.class, args); }

    @GetMapping("/health")
    public String health() { return "ready"; }

    @GetMapping("/probe")
    public String probe() { return "ok"; }

    @PostMapping("/orders/{id}")
    public String order(@PathVariable int id, @RequestBody String body) throws Exception {
        return execute("select ?", id) + "/" + body;
    }

    @GetMapping("/background")
    public int background() {
        return CompletableFuture.supplyAsync(() -> {
            try { return execute("select ? /* background */", 73); }
            catch (SQLException e) { throw new CompletionException(e); }
        }).thenCombineAsync(CompletableFuture.completedFuture(0), (value, offset) -> {
            try { return execute("select ? /* continuation */", value + offset); }
            catch (SQLException e) { throw new CompletionException(e); }
        }).join();
    }

    @GetMapping("/parallel/{id}")
    public int parallel(@PathVariable int id, @RequestParam(defaultValue = "thread") String mode) throws Exception {
        Future<Integer> pooled = worker.submit(() -> execute("select ? /* pooled */", id));
        CompletableFuture<Integer> virtual = new CompletableFuture<>();
        Runnable sql = () -> {
            try { virtual.complete(execute("select ? /* virtual */", id)); }
            catch (Throwable failure) { virtual.completeExceptionally(failure); }
        };
        // The sample also builds on Java 17; this endpoint exercises the Java 21 API.
        if ("thread".equals(mode)) {
            Thread.class.getMethod("startVirtualThread", Runnable.class).invoke(null, sql);
        } else {
            ExecutorService executor = (ExecutorService) Executors.class.getMethod("newVirtualThreadPerTaskExecutor").invoke(null);
            try {
                if ("submit".equals(mode)) executor.submit(sql); else executor.execute(sql);
            } finally { executor.shutdown(); }
        }
        return pooled.get() + virtual.get();
    }

    @GetMapping("/untracked")
    public int untracked() throws Exception {
        return worker.submit(() -> execute("select ? /* orphan */", 81)).get();
    }

    @PreDestroy public void stopWorker() { worker.shutdownNow(); }

    private int execute(String sql, int id) throws SQLException {
        try (var connection = DriverManager.getConnection(System.getenv("SMOKE_JDBC_URL"),
                     System.getenv("SMOKE_DB_USER"), System.getenv("SMOKE_DB_PASSWORD"));
             var query = connection.prepareStatement(sql)) {
            query.setInt(1, id);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("No row returned");
                return rows.getInt(1);
            }
        }
    }
}
