package io.jvmscope.jdbc;

import io.jvmscope.core.plugin.DbPlugin;
import io.jvmscope.core.plugin.InstrumentationPoint;
import io.jvmscope.proto.v1.SqlRecord;
import java.net.URI;
import java.net.URISyntaxException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import static net.bytebuddy.matcher.ElementMatchers.*;

abstract class JdbcPlugin implements DbPlugin {
    private final Map<Connection, String> targets = Collections.synchronizedMap(new WeakHashMap<>());

    final List<InstrumentationPoint> bind(String... classes) {
        List<InstrumentationPoint> points = new ArrayList<>();
        for (String type : classes) {
            points.add(new InstrumentationPoint(type,
                    isPublic().and(not(isAbstract())).and(not(isBridge())).and(
                            namedOneOf("execute", "executeQuery", "executeUpdate", "executeLargeUpdate",
                                    "executeBatch", "executeLargeBatch"))
                            .and(takesArguments(0).or(takesArgument(0, String.class))), ExecuteAdvice.class));
        }
        return points;
    }

    final SqlRecord.Builder record(Object statement) {
        SqlRecord.Builder record = SqlRecord.newBuilder().setDbType(id()).setAffectedRows(-1);
        if (statement instanceof Statement) {
            try {
                Connection connection = ((Statement) statement).getConnection();
                if (connection != null) {
                    String target = targets.get(connection);
                    if (target == null) {
                        target = target(DriverAccess.call(connection, "getURL"));
                        targets.put(connection, target);
                    }
                    record.setDbTarget(target);
                }
            } catch (SQLException ignored) {
                // Closed statement; the execution itself will supply the error.
            }
        }
        return record;
    }

    static String target(Object value) {
        if (!(value instanceof String) || !((String) value).startsWith("jdbc:")) return "";
        try {
            URI uri = new URI(((String) value).substring(5));
            String path = uri.getRawPath();
            if (uri.getHost() == null || path == null || !path.matches("/[a-zA-Z0-9_.$%-]*")) return "";
            return uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort()) + path;
        } catch (URISyntaxException malformed) {
            return "";
        }
    }

    static String text(Object value, int limit) {
        if (!(value instanceof String) || limit <= 0) return "";
        String sql = (String) value;
        return sql.length() <= limit ? sql : sql.substring(0, limit);
    }

    static List<?> list(Object value) {
        return value instanceof List ? (List<?>) value : Collections.emptyList();
    }

    static void append(StringBuilder buffer, String sql, int limit) {
        if (sql.isEmpty() || buffer.length() >= limit) return;
        if (buffer.length() > 0) buffer.append("; ", 0, Math.min(2, limit - buffer.length()));
        buffer.append(sql, 0, Math.min(sql.length(), limit - buffer.length()));
    }
}
