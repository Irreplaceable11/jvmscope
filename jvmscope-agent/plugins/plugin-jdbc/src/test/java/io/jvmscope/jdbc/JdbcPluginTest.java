package io.jvmscope.jdbc;

import io.jvmscope.bootstrap.Spy;
import io.jvmscope.core.plugin.InstrumentationPoint;
import io.jvmscope.proto.v1.SqlRecord;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.pool.TypePool;
import org.junit.Assume;
import org.junit.Test;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.sql.*;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import static org.junit.Assert.*;

public class JdbcPluginTest {
    public static class Prepared {
        boolean rendered;
        public String getPreparedSql() { return "select ?"; }
        public String asSql() { rendered = true; return "select 10"; }
    }

    @Test public void templatesAndTargetsExcludeBindingsAndCredentials() {
        MySqlPlugin plugin = new MySqlPlugin();
        Prepared prepared = new Prepared();
        assertEquals("select ?", plugin.describe(prepared, null, false, 256, false).getSql());
        assertEquals("sele", plugin.describe(prepared, null, false, 4, false).getSqlTemplate());
        assertFalse(prepared.rendered);
        assertEquals("db.example:3306/orders",
                JdbcPlugin.target("jdbc:mysql://user:password@db.example:3306/orders?sessionVariables=private"));
        assertEquals("", JdbcPlugin.target("jdbc:mysql://address=(user=private)(password=private)/orders"));
    }

    /** Supply the connector jar, empty test database URL and credentials via JVMSCOPE_TEST_JDBC_* variables. */
    @Test public void readsActualDriverStatements() throws Exception {
        String jar = System.getenv("JVMSCOPE_TEST_JDBC_DRIVER");
        Assume.assumeTrue("Live JDBC test requires a driver and a temporary database", jar != null);
        String url = System.getenv("JVMSCOPE_TEST_JDBC_URL");
        boolean mysql = url.startsWith("jdbc:mysql:");
        JdbcPlugin plugin = mysql ? new MySqlPlugin() : new PostgresPlugin();
        Set<String> intercepted = new HashSet<>();
        Spy.Handler original = Spy.HANDLER;
        Spy.HANDLER = new Spy.Handler() {
            public Spy.Scope enter(String pluginId, Object request, Object response) { return null; }
            public Spy.Scope sqlEnter(String pluginId, Object statement, String sql, boolean batch) {
                intercepted.add(pluginId + (batch ? ":batch" : sql == null ? ":prepared" : ":plain"));
                return null;
            }
        };
        try (URLClassLoader drivers = new URLClassLoader(new URL[]{new File(jar).toURI().toURL()}, getClass().getClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                for (InstrumentationPoint point : plugin.points()) {
                    if (point.className.equals(name)) {
                        ClassFileLocator locator = ClassFileLocator.ForClassLoader.of(this);
                        byte[] bytes = new ByteBuddy().redefine(TypePool.Default.of(locator).describe(name).resolve(), locator)
                                .visit(Advice.to(point.advice).on(point.methods)).make().getBytes();
                        return defineClass(name, bytes, 0, bytes.length);
                    }
                }
                return super.findClass(name);
            }
        }) {
            Class<?> driverType;
            try {
                driverType = drivers.loadClass(mysql ? "com.mysql.cj.jdbc.Driver" : "org.postgresql.Driver");
            } catch (ClassNotFoundException legacy) {
                driverType = drivers.loadClass("com.mysql.jdbc.Driver");
            }
            Driver driver = (Driver) driverType.getConstructor().newInstance();
            Properties properties = new Properties();
            properties.setProperty("user", System.getenv("JVMSCOPE_TEST_JDBC_USER"));
            properties.setProperty("password", System.getenv("JVMSCOPE_TEST_JDBC_PASSWORD"));
            try (Connection connection = driver.connect(url, properties); Statement plain = connection.createStatement()) {
                plain.execute("CREATE TEMPORARY TABLE scope_plugin_test (sample_value integer)");
                String insert = "insert into scope_plugin_test values (?)";
                try (PreparedStatement prepared = connection.prepareStatement(insert)) {
                    prepared.setInt(1, 817235);
                    SqlRecord template = plugin.describe(prepared, null, false, 4096, false).build();
                    assertEquals(insert, template.getSql());
                    assertEquals(template.getSqlTemplate(), template.getSql());
                    assertTrue(template.getDbTarget(), template.getDbTarget().contains("127.0.0.1:"));
                    SqlRecord real = plugin.describe(prepared, null, true, 4096, false).build();
                    assertTrue(real.getSql(), real.getSql().contains("817235"));
                    assertEquals(insert, real.getSqlTemplate());
                    assertEquals(1, prepared.executeUpdate());
                    prepared.addBatch();
                    prepared.setInt(1, 19);
                    prepared.addBatch();
                    prepared.setInt(1, 999);
                    SqlRecord batch = plugin.describe(prepared, null, true, 4096, true).build();
                    assertEquals(2, batch.getBatchSize());
                    assertEquals(insert, batch.getSqlTemplate());
                    assertFalse(batch.getSql(), batch.getSql().contains("999"));
                    assertEquals(2, prepared.executeBatch().length);
                }
                plain.addBatch("insert into scope_plugin_test values (31)");
                plain.addBatch("insert into scope_plugin_test values (42)");
                SqlRecord plainBatch = plugin.describe(plain, null, false, 4096, true).build();
                assertEquals(2, plainBatch.getBatchSize());
                assertTrue(plainBatch.getSql(), plainBatch.getSql().contains("31"));
                assertTrue(plainBatch.getSql(), plainBatch.getSql().contains("42"));
                assertEquals(2, plain.executeBatch().length);
            }
            assertTrue(intercepted.toString(), intercepted.contains(plugin.id() + ":prepared"));
            assertTrue(intercepted.toString(), intercepted.contains(plugin.id() + ":batch"));
            assertTrue(intercepted.toString(), intercepted.contains(plugin.id() + ":plain"));
        } finally {
            Spy.HANDLER = original;
        }
    }
}
