package io.jvmscope.jdbc;

import io.jvmscope.core.plugin.InstrumentationPoint;
import io.jvmscope.proto.v1.SqlRecord;
import java.util.List;
import static io.jvmscope.jdbc.DriverAccess.*;

public final class PostgresPlugin extends JdbcPlugin {
    @Override public String id() { return "postgresql"; }

    @Override public List<InstrumentationPoint> points() {
        return bind("org.postgresql.jdbc.PgStatement", "org.postgresql.jdbc.PgPreparedStatement");
    }

    @Override
    public SqlRecord.Builder describe(Object statement, String sql, boolean real, int limit, boolean batch) {
        SqlRecord.Builder record = record(statement);
        if (sql != null) {
            String literal = text(sql, limit);
            return record.setSql(literal).setSqlTemplate(literal);
        }
        Object prepared = field(statement, "preparedQuery");
        Object key = field(prepared, "key");
        String template = text(key instanceof String ? key : field(key, "sql"), limit);
        if (template.isEmpty()) template = text(call(field(prepared, "query"), "getNativeSql"), limit);
        String display = template;
        if (batch) {
            List<?> queries = list(field(statement, "batchStatements"));
            List<?> parameters = list(field(statement, "batchParameters"));
            record.setBatchSize(parameters.size());
            StringBuilder joined = new StringBuilder();
            if (real || prepared == null) {
                for (int i = 0; i < parameters.size() && joined.length() < limit && !queries.isEmpty(); i++) {
                    // pgjdbc keeps one Query for all bindings when batched inserts can be rewritten.
                    Object query = queries.get(queries.size() == 1 ? 0 : i);
                    Object entry = real ? invoke(query, "toString", "org.postgresql.core.ParameterList", parameters.get(i)) : null;
                    if (!(entry instanceof String)) entry = call(query, "getNativeSql");
                    append(joined, text(entry, limit), limit);
                }
            }
            if (prepared == null) template = joined.toString();
            if (joined.length() > 0) display = joined.toString();
        } else if (real && prepared != null) {
            Object rendered = call(statement, "toString");
            if (rendered instanceof String) display = text(rendered, limit);
        }
        return record.setSqlTemplate(template).setSql(display);
    }
}
