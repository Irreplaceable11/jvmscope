package io.jvmscope.test;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.*;

@SpringBootApplication
@RestController
public class SampleApp {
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
        }).join();
    }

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
