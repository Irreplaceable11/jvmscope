package io.jvmscope.server;

import io.jvmscope.proto.v1.AgentConfig;
import io.jvmscope.proto.v1.SqlMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class AppConfig {
    static AgentConfig defaults(int interval) {
        return AgentConfig.newBuilder().setVersion(1).setEnabled(true).setReportIntervalSec(interval)
                .setRequestSampleRate(0.05).setSlowThresholdMs(1000).setMaxSqlLen(4096)
                .setMaxSqlPerRequest(100).setMaxBodyBytes(4096).setMaxEndpoints(2000)
                .addAllMaskedKeys(List.of("password", "passwd", "pwd", "token", "secret", "authorization"))
                .addAllExcludePaths(List.of("/actuator/**", "/health", "/favicon.ico")).build();
    }

    static Map<String, Object> view(AgentConfig config) {
        var fields = new LinkedHashMap<String, Object>();
        for (var field : AgentConfig.getDescriptor().getFields()) {
            fields.put(field.getJsonName(), config.getField(field));
        }
        fields.put("sqlMode", config.getSqlMode() == SqlMode.SQL_MODE_REAL ? "REAL" : "TEMPLATE");
        return fields;
    }

    static AgentConfig update(AgentConfig old, Map<String, Object> changes) {
        var next = old.toBuilder();
        for (var entry : changes.entrySet()) {
            var value = entry.getValue();
            switch (entry.getKey()) {
                case "sqlMode" -> {
                    if ("TEMPLATE".equals(value)) next.setSqlMode(SqlMode.SQL_MODE_TEMPLATE);
                    else if ("REAL".equals(value)) next.setSqlMode(SqlMode.SQL_MODE_REAL);
                    else throw invalid("sqlMode");
                }
                case "enabled" -> next.setEnabled(bool(value));
                case "captureBody" -> next.setCaptureBody(bool(value));
                case "captureOrphanSql" -> next.setCaptureOrphanSql(bool(value));
                case "traceMethods" -> next.setTraceMethods(bool(value));
                case "methodPackages" -> {
                    var packages = strings(value).stream().map(String::trim).distinct().toList();
                    if (packages.stream().anyMatch(p -> !javax.lang.model.SourceVersion.isName(p)))
                        throw invalid("methodPackages");
                    next.clearMethodPackages().addAllMethodPackages(packages);
                }
                case "requestSampleRate" -> {
                    if (!(value instanceof Number n) || !(n.doubleValue() >= 0 && n.doubleValue() <= 1)) throw invalid("requestSampleRate");
                    next.setRequestSampleRate(n.doubleValue());
                }
                case "reportIntervalSec" -> next.setReportIntervalSec(integer(value, 1, 3600));
                case "slowThresholdMs" -> next.setSlowThresholdMs(integer(value, 0, 3_600_000));
                case "maxSqlLen" -> next.setMaxSqlLen(integer(value, 1, 65536));
                case "maxSqlPerRequest" -> next.setMaxSqlPerRequest(integer(value, 0, 1000));
                case "maxBodyBytes" -> next.setMaxBodyBytes(integer(value, 0, 65536));
                case "maxEndpoints" -> next.setMaxEndpoints(integer(value, 1, 10000));
                case "maskedKeys" -> next.clearMaskedKeys().addAllMaskedKeys(strings(value));
                case "excludePaths" -> next.clearExcludePaths().addAllExcludePaths(strings(value));
                case "version" -> {
                    if (!(value instanceof Number n) || n.longValue() != old.getVersion()) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "Configuration version changed");
                    }
                }
                default -> throw invalid(entry.getKey());
            }
        }
        if (next.getTraceMethods() && next.getMethodPackagesCount() == 0) throw invalid("methodPackages");
        if (old.equals(next.build())) return old;
        return next.setVersion(Math.incrementExact(old.getVersion())).build();
    }

    private static boolean bool(Object value) {
        if (value instanceof Boolean b) return b;
        throw invalid("boolean");
    }

    private static int integer(Object value, int min, int max) {
        if (!(value instanceof Integer n) || n < min || n > max) throw invalid("integer");
        return n;
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> values) || values.size() > 100
                || values.stream().anyMatch(item -> !(item instanceof String s) || s.isBlank() || s.length() > 512)) {
            throw invalid("string list");
        }
        return values.stream().map(String.class::cast).toList();
    }

    private static ResponseStatusException invalid(String field) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid configuration field " + field);
    }
}
