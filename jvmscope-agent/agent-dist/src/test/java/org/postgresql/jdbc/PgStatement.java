package org.postgresql.jdbc;

/** An intentionally incompatible test-only driver. Instance Advice cannot bind a static receiver. */
public final class PgStatement {
    public static boolean execute(String sql) { return "fixture".equals(sql); }
}
