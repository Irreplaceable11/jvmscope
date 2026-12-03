package io.jvmscope.server;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.GeneralSecurityException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
final class AppRegistry implements AutoCloseable {
    record Credential(String id, String token) {}
    record Summary(String id, long instanceCount, long onlineCount, long createdAt) {}
    private record Registered(String id, String digest, String nonce, long createdAt, AppStore store) {}

    private static final SecureRandom RANDOM = new SecureRandom();
    private final Map<String, Registered> apps = new ConcurrentHashMap<>();
    private final Map<String, AppStore> tokens = new ConcurrentHashMap<>();
    private final Settings settings;
    private final Path directory;
    private final Connection catalog;
    private final byte[] adminHash;
    private final byte[] passwordHash;
    private final SecretKeySpec setupKey;

    AppRegistry(Settings settings) throws IOException, SQLException {
        this.settings = settings;
        if (settings.queueCapacity() < 1 || settings.queueCapacity() > 4096
                || settings.reportIntervalSec() < 1 || settings.reportIntervalSec() > 3600) {
            throw new IllegalArgumentException("Invalid queue capacity or report interval");
        }
        adminHash = settings.adminToken().isBlank() ? null : hash(settings.adminToken());
        passwordHash = settings.adminPassword().isBlank() ? null : hash(settings.adminPassword());
        if (passwordHash != null && settings.adminUsername().isBlank())
            throw new IllegalArgumentException("Configure jvmscope.admin-username with jvmscope.admin-password");
        directory = Files.createDirectories(settings.dataDir().resolve("apps"));
        catalog = DriverManager.getConnection("jdbc:sqlite:" + settings.dataDir().resolve("meta.db").toAbsolutePath());
        try {
            catalog.setAutoCommit(false);
            try (var sql = catalog.createStatement()) {
                sql.execute("""
                        CREATE TABLE IF NOT EXISTS apps(id TEXT PRIMARY KEY, digest TEXT UNIQUE,
                          created_at INTEGER NOT NULL, seed_digest TEXT, setup_nonce TEXT)""");
                // Serialize catalog migration and key creation across server starts.
                sql.executeUpdate("UPDATE apps SET digest=digest WHERE 0");
                boolean needsMigration;
                try (var columns = sql.executeQuery("SELECT name FROM pragma_table_info('apps') WHERE name='setup_nonce'")) {
                    needsMigration = !columns.next();
                }
                if (needsMigration) sql.execute("ALTER TABLE apps ADD COLUMN setup_nonce TEXT");
            }
            Path keyFile = settings.dataDir().resolve("agent-setup.key");
            if (Files.notExists(keyFile)) {
                Path staged = Files.createTempFile(settings.dataDir(), "agent-setup-", ".tmp");
                try {
                    Files.write(staged, randomBytes());
                    Files.move(staged, keyFile);
                } finally {
                    Files.deleteIfExists(staged);
                }
            }
            byte[] key = Files.readAllBytes(keyFile);
            if (key.length != 32) throw new IOException("Invalid agent-setup.key");
            setupKey = new SecretKeySpec(key, "HmacSHA256");
            try (var insert = catalog.prepareStatement("""
                    INSERT INTO apps(id,digest,created_at,seed_digest) VALUES(?,?,?,?)
                    ON CONFLICT(id) DO UPDATE SET digest=excluded.digest,seed_digest=excluded.seed_digest,setup_nonce=NULL
                    WHERE apps.digest IS NOT NULL AND apps.seed_digest IS NOT NULL
                      AND apps.seed_digest<>excluded.seed_digest""")) {
                for (var entry : settings.apps().entrySet()) {
                    String digest = entry.getValue().toLowerCase(Locale.ROOT);
                    if (!validId(entry.getKey()) || !digest.matches("[0-9a-f]{64}") || adminDigest(digest))
                        throw new IllegalArgumentException("Invalid application ID or credential");
                    insert.setString(1, entry.getKey());
                    insert.setString(2, digest);
                    insert.setLong(3, System.currentTimeMillis());
                    insert.setString(4, digest);
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            try (var sql = catalog.createStatement(); var rows = sql.executeQuery("SELECT id,digest,created_at,setup_nonce FROM apps")) {
                while (rows.next()) {
                    String id = rows.getString(1), digest = rows.getString(2);
                    if (!validId(id)) throw new IllegalStateException("Invalid application ID in catalog");
                    if (digest == null) {
                        removeData(id);
                    } else {
                        if (adminDigest(digest)) throw new IllegalStateException("Admin and ingest credentials must be distinct");
                        publish(new Registered(id, digest, rows.getString(4), rows.getLong(3), open(id)));
                    }
                }
            }
            if (apps.isEmpty() && adminHash == null && passwordHash == null)
                throw new IllegalArgumentException("Configure jvmscope.admin-username and jvmscope.admin-password");
            catalog.commit();
            catalog.setAutoCommit(true);
        } catch (RuntimeException | IOException | SQLException e) {
            close();
            throw e;
        }
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[a-z0-9][a-z0-9_-]{0,62}");
    }

    private AppStore open(String id) throws SQLException {
        return new AppStore(dbFile(id,".db"), settings.queueCapacity(), settings.reportIntervalSec(), settings.hardening());
    }

    private Path dbFile(String id, String suffix) {
        // Windows treats these names as devices even with a .db extension.
        boolean device = java.io.File.separatorChar == '\\' && id.matches("con|prn|aux|nul|com[1-9]|lpt[1-9]");
        return directory.resolve((device ? "_" : "") + id + suffix);
    }

    private void publish(Registered app) {
        apps.put(app.id(), app);
        registerDigest(app.digest(), app.store());
        registerDigest(hashHex(visibleToken(app)), app.store());
    }

    private void registerDigest(String digest, AppStore store) {
        var other = tokens.putIfAbsent(digest, store);
        if (other != null && other != store) throw new IllegalStateException("Duplicate application credential");
    }

    private void revoke(Registered app) {
        tokens.remove(app.digest(), app.store());
        tokens.remove(hashHex(visibleToken(app)), app.store());
    }

    AppStore authenticate(String auth) {
        if (auth == null || !auth.startsWith("Bearer ")) return null;
        return tokens.get(hashHex(auth.substring(7)));
    }

    boolean isAdmin(String auth) {
        return adminHash != null && auth != null && auth.startsWith("Bearer ")
                && MessageDigest.isEqual(adminHash, hash(auth.substring(7)));
    }

    boolean validLogin(String username, String password) {
        return passwordHash != null && password != null && settings.adminUsername().equals(username)
                && MessageDigest.isEqual(passwordHash, hash(password));
    }

    private boolean adminDigest(String digest) {
        byte[] bytes = HexFormat.of().parseHex(digest);
        return (adminHash != null && MessageDigest.isEqual(adminHash, bytes))
                || (passwordHash != null && MessageDigest.isEqual(passwordHash, bytes));
    }

    AppStore get(String id) {
        var app = apps.get(id);
        return app == null ? null : app.store();
    }

    List<Summary> list() throws Exception {
        var result = new ArrayList<Summary>();
        for (var app : apps.values()) {
            long cutoff = System.currentTimeMillis() - app.store().config().getReportIntervalSec() * 3000L;
            result.add(app.store().read(c -> {
                try (var count = c.prepareStatement("SELECT COUNT(*),COUNT(CASE WHEN last_seen>=? THEN 1 END) FROM instances")) {
                    count.setLong(1, cutoff);
                    try (var row = count.executeQuery()) {
                        row.next();
                        return new Summary(app.id(), row.getLong(1), row.getLong(2), app.createdAt());
                    }
                }
            }));
        }
        result.sort(java.util.Comparator.comparing(Summary::id));
        return result;
    }

    synchronized Credential create(String id) throws IOException, SQLException {
        if (!validId(id)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid application ID");
        if (apps.containsKey(id)) throw new ResponseStatusException(HttpStatus.CONFLICT, "Application already exists");
        try (var check = catalog.prepareStatement("SELECT digest FROM apps WHERE id=?")) {
            check.setString(1, id);
            try (var row = check.executeQuery()) {
                if (row.next()) removeData(id); // Retry an interrupted deletion before allowing ID reuse.
                else if (Files.exists(dbFile(id,".db")))
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Application database already exists");
            }
        }
        String nonce = newNonce(), token = setupToken(id, nonce), digest = hashHex(token);
        long now = System.currentTimeMillis();
        try (var save = catalog.prepareStatement("""
                INSERT INTO apps(id,digest,created_at,setup_nonce) VALUES(?,?,?,?) ON CONFLICT(id) DO UPDATE
                SET digest=excluded.digest, created_at=excluded.created_at, seed_digest=NULL, setup_nonce=excluded.setup_nonce""")) {
            save.setString(1,id);
            save.setString(2,digest);
            save.setLong(3,now);
            save.setString(4,nonce);
            save.executeUpdate();
        }
        try {
            publish(new Registered(id,digest,nonce,now,open(id)));
        } catch (SQLException failure) {
            updateDigest(id,null,null);
            removeData(id);
            throw failure;
        }
        return new Credential(id,token);
    }

    synchronized Credential rotate(String id) throws SQLException {
        var old = require(id);
        String nonce = newNonce(), token = setupToken(id, nonce), digest = hashHex(token);
        updateDigest(id,digest,nonce);
        revoke(old);
        publish(new Registered(id,digest,nonce,old.createdAt(),old.store()));
        return new Credential(id,token);
    }

    synchronized void delete(String id) throws SQLException, IOException {
        var app = require(id);
        // The tombstone also prevents a configured bootstrap token from resurrecting the app on restart.
        updateDigest(id,null,null);
        revoke(app);
        apps.remove(id);
        app.store().close();
        removeData(id);
    }

    private void removeData(String id) throws IOException {
        for (String suffix : List.of(".db-wal",".db-shm",".db-journal",".db"))
            Files.deleteIfExists(dbFile(id,suffix));
    }

    private Registered require(String id) {
        var app = apps.get(id);
        if (app == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return app;
    }

    Credential credential(String id) {
        return new Credential(id, visibleToken(require(id)));
    }

    private String visibleToken(Registered app) {
        if (app.nonce() != null) return setupToken(app.id(), app.nonce());
        // A digest-only application keeps its original credential alongside a reproducible setup token.
        return setupToken(app.id(), "legacy:" + app.digest());
    }

    private void updateDigest(String id, String digest, String nonce) throws SQLException {
        try (var sql = catalog.prepareStatement("UPDATE apps SET digest=?, setup_nonce=? WHERE id=?")) {
            sql.setString(1,digest);
            sql.setString(2,nonce);
            sql.setString(3,id);
            sql.executeUpdate();
        }
    }

    private String setupToken(String id, String nonce) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(setupKey);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    mac.doFinal((id + ":" + nonce).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] randomBytes() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static String newNonce() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes());
    }

    static String hashHex(String token) { return HexFormat.of().formatHex(hash(token)); }

    private static byte[] hash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @PreDestroy @Override
    public synchronized void close() {
        tokens.clear();
        apps.values().forEach(app -> app.store().close());
        apps.clear();
        try { catalog.close(); } catch (SQLException e) { throw new IllegalStateException(e); }
    }
}
