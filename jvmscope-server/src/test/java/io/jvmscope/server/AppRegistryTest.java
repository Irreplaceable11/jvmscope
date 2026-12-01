package io.jvmscope.server;

import io.jvmscope.proto.v1.Instance;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class AppRegistryTest {
    @TempDir Path directory;

    @Test void explicitSeedChangeUpdatesOnlyAnImportedApplication() throws Exception {
        var prior = new Settings("demo", "first", "admin", Map.of(), directory, 0, 16, 10);
        var current = new Settings("demo", "second", "admin", Map.of(), directory, 0, 16, 10);
        try (var apps = new AppRegistry(prior)) {
            assertNotNull(apps.authenticate("Bearer first"));
        }
        try (var apps = new AppRegistry(current)) {
            assertNull(apps.authenticate("Bearer first"));
            assertNotNull(apps.authenticate("Bearer second"));
            apps.delete("demo");
            apps.create("demo");
        }
        try (var apps = new AppRegistry(prior)) {
            assertNotNull(apps.get("demo"));
            assertNull(apps.authenticate("Bearer first"));
            assertNull(apps.authenticate("Bearer second"));
        }
    }

    @Test void rotationDeletionAndReuseSurviveRestart() throws Exception {
        var settings = new Settings("seed", "initial", "admin", Map.of(), directory, 0, 16, 10);
        AppRegistry.Credential rotated;
        try (var apps = new AppRegistry(settings)) {
            rotated = apps.rotate("seed");
            assertNull(apps.authenticate("Bearer initial"));
            var fresh = apps.create("orders");
            assertSame(apps.get("orders"), apps.authenticate("Bearer " + fresh.token()));
            assertFalse(apps.isAdmin("Bearer " + fresh.token()));
            assertThrows(ResponseStatusException.class, () -> apps.create("orders"));
            assertThrows(ResponseStatusException.class, () -> apps.create("../orders"));
            apps.get("seed").register(Instance.newBuilder().setInstanceId("old").build()).join();
            assertEquals(1, apps.list().getLast().onlineCount());
        }
        try (var apps = new AppRegistry(settings)) {
            var old = apps.authenticate("Bearer " + rotated.token());
            assertNotNull(old);
            apps.delete("seed");
            assertNull(apps.authenticate("Bearer " + rotated.token()));
            assertThrows(ResponseStatusException.class, () -> old.instances(10));
            assertFalse(Files.exists(directory.resolve("apps/seed.db")));
        }
        try (var apps = new AppRegistry(settings)) {
            assertNull(apps.get("seed"));
            assertNull(apps.authenticate("Bearer initial"));
            apps.create("seed");
            assertTrue(apps.get("seed").instances(10).isEmpty());
        }
    }
}
