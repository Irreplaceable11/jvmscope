package io.jvmscope.core.plugin;

import io.jvmscope.proto.v1.SqlRecord;

public interface DbPlugin extends Plugin {
    SqlRecord.Builder describe(Object statement, String sql, boolean real, int maxSqlLength, boolean batch);
}
