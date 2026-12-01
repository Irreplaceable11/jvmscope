package io.jvmscope.jdbc;

import io.jvmscope.core.plugin.InstrumentationPoint;
import io.jvmscope.proto.v1.SqlRecord;
import java.util.List;
import static io.jvmscope.jdbc.DriverAccess.call;

public final class MySqlPlugin extends JdbcPlugin {
    @Override public String id() { return "mysql"; }

    @Override public List<InstrumentationPoint> points() {
        return bind("com.mysql.cj.jdbc.StatementImpl", "com.mysql.cj.jdbc.ClientPreparedStatement",
                "com.mysql.cj.jdbc.ServerPreparedStatement", "com.mysql.jdbc.StatementImpl",
                "com.mysql.jdbc.PreparedStatement", "com.mysql.jdbc.ServerPreparedStatement");
    }

    @Override
    public SqlRecord.Builder describe(Object statement, String sql, boolean real, int limit, boolean batch) {
        SqlRecord.Builder record = record(statement);
        String template = text(sql == null ? call(statement, "getPreparedSql") : sql, limit);
        String display = template;
        if (batch) {
            List<?> items = list(call(statement, "getBatchedArgs"));
            record.setBatchSize(items.size());
            if (template.isEmpty()) {
                StringBuilder joined = new StringBuilder();
                for (Object item : items) {
                    if (joined.length() >= limit) break;
                    append(joined, text(item, limit), limit);
                }
                display = template = joined.toString();
            }
            // Connector/J renders current bindings. They can differ from the copies queued by addBatch().
        } else if (real && sql == null) {
            Object rendered = call(statement, "asSql");
            if (rendered == null) rendered = call(call(statement, "getQuery"), "asSql");
            if (rendered instanceof String) display = text(rendered, limit);
        }
        return record.setSqlTemplate(template).setSql(display);
    }
}
