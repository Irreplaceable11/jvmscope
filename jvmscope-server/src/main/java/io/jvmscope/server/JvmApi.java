package io.jvmscope.server;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/apps/{app}")
final class JvmApi {
    private final AppRegistry apps;

    JvmApi(AppRegistry apps) {
        this.apps = apps;
    }

    private AppStore authorize(String app, String auth) {
        AdminApi.authorize(apps, auth);
        var store = apps.get(app);
        if (store == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return store;
    }

    @GetMapping("/instances")
    List<AppStore.InstanceRow> instances(@PathVariable("app") String app,
            @RequestHeader(value="Authorization", required=false) String auth) throws Exception {
        var store = authorize(app, auth);
        return store.instances(store.config().getReportIntervalSec());
    }

    @GetMapping("/instances/{id}/jvm")
    List<Map<String,Object>> metrics(@PathVariable("app") String app, @PathVariable("id") String id,
            @RequestHeader(value="Authorization", required=false) String auth,
            @RequestParam(name="from", required=false) Long from,
            @RequestParam(name="to", required=false) Long to,
            @RequestParam(name="metrics", required=false) String metrics,
            @RequestParam(name="limit", defaultValue="500") int limit) throws Exception {
        var store = authorize(app, auth);
        long start = from == null ? 0 : from;
        long end = to == null ? Long.MAX_VALUE : to;
        if (start < 0 || end < start || limit < 1 || limit > 2000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var fields = JvmQuery.fields(metrics);
        // With an explicit chart range, sample across its full width. Legacy callers get the latest N raw samples.
        long step = from != null && to != null && end > start ? 1 + (end-start-1)/limit : 0;
        return store.metrics(id, start, end, limit, step, fields);
    }

    @GetMapping("/config")
    Map<String,Object> config(@PathVariable("app") String app,
            @RequestHeader(value="Authorization", required=false) String auth) {
        return AppConfig.view(authorize(app,auth).config());
    }

    @PutMapping("/config")
    Map<String,Object> config(@PathVariable("app") String app,
            @RequestHeader(value="Authorization", required=false) String auth, @RequestBody Map<String,Object> changes) {
        return AppConfig.view(authorize(app,auth).updateConfig(changes));
    }

    @GetMapping("/endpoints")
    List<TraceQuery.Endpoint> endpoints(@PathVariable("app") String app,
            @RequestHeader(value="Authorization", required=false) String auth,
            @RequestParam(name="from", required=false) Long from, @RequestParam(name="to", required=false) Long to) throws Exception {
        var store = authorize(app,auth);
        var range = range(from,to);
        return store.read(c -> TraceQuery.endpoints(c, range.from(), range.to(), false));
    }

    @GetMapping("/overview")
    TraceQuery.Overview overview(@PathVariable("app") String app,
            @RequestHeader(value="Authorization", required=false) String auth,
            @RequestParam(name="from", required=false) Long from, @RequestParam(name="to", required=false) Long to) throws Exception {
        var store = authorize(app,auth);
        var range = range(from,to);
        return store.read(c -> TraceQuery.overview(c, range.from, range.to, range.step(store.config().getReportIntervalSec())));
    }

    @GetMapping("/endpoints/trend")
    List<TraceQuery.TrendPoint> trend(@PathVariable("app") String app,
            @RequestHeader(value="Authorization", required=false) String auth,
            @RequestParam(name="from", required=false) Long from, @RequestParam(name="to", required=false) Long to,
            @RequestParam("method") String method, @RequestParam("route") String route) throws Exception {
        var store = authorize(app,auth);
        var range = range(from,to);
        if (route.length() > 8192 || method.length() > 32) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return store.read(c -> TraceQuery.trend(c, range.from, range.to, range.step(store.config().getReportIntervalSec()), method, route));
    }

    @GetMapping("/requests")
    List<TraceQuery.RequestRow> requests(@PathVariable("app") String app,
            @RequestHeader(value="Authorization", required=false) String auth,
            @RequestParam(name="from", required=false) Long from, @RequestParam(name="to", required=false) Long to,
            @RequestParam(name="route", required=false) String route, @RequestParam(name="status", required=false) Integer status,
            @RequestParam(name="minMs", defaultValue="0") double minMs, @RequestParam(name="keyword", defaultValue="") String keyword,
            @RequestParam(name="page", defaultValue="1") int page, @RequestParam(name="limit", defaultValue="50") int limit,
            @RequestParam(name="method", required=false) String method) throws Exception {
        var store = authorize(app,auth);
        var range = range(from,to);
        if (limit < 1 || limit > 200 || page < 1 || minMs < 0 || !Double.isFinite(minMs) || keyword.length() > 512
                || route != null && route.length() > 8192 || method != null && method.length() > 32) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return store.read(c -> TraceQuery.requests(c,range.from(),range.to(),route,method,status,minMs,keyword,limit,page));
    }

    @GetMapping("/requests/{id}/{traceId}")
    TraceQuery.Detail detail(@PathVariable("app") String app, @PathVariable("id") String id,
            @PathVariable("traceId") String traceId, @RequestHeader(value="Authorization", required=false) String auth) throws Exception {
        var store = authorize(app,auth);
        try {
            long trace = Long.parseUnsignedLong(traceId);
            return store.read(c -> TraceQuery.detail(c,id,trace));
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid trace ID");
        }
    }

    @GetMapping("/sql/slow")
    List<TraceQuery.SlowSql> slowSql(@PathVariable("app") String app,
            @RequestHeader(value="Authorization", required=false) String auth,
            @RequestParam(name="from", required=false) Long from, @RequestParam(name="to", required=false) Long to,
            @RequestParam(name="top", defaultValue="20") int top) throws Exception {
        var store = authorize(app,auth);
        var range = range(from,to);
        if (top < 1 || top > 200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return store.read(c -> TraceQuery.slowSql(c,range.from(),range.to(),top));
    }

    record SqlTemplate(String dbType, String sqlTemplate) {}

    @GetMapping("/sql/slow/samples")
    List<TraceQuery.SqlSample> samples(@PathVariable("app") String app, @RequestHeader(value="Authorization", required=false) String auth,
            @RequestParam(name="from", required=false) Long from, @RequestParam(name="to", required=false) Long to,
            @RequestParam("dbType") String dbType, @RequestParam("sqlTemplate") String sqlTemplate) throws Exception {
        return samples(app, auth, from, to, new SqlTemplate(dbType, sqlTemplate));
    }

    @PostMapping("/sql/slow/samples")
    List<TraceQuery.SqlSample> samples(@PathVariable("app") String app, @RequestHeader(value="Authorization", required=false) String auth,
            @RequestParam(name="from", required=false) Long from, @RequestParam(name="to", required=false) Long to,
            @RequestBody SqlTemplate key) throws Exception {
        var store = authorize(app,auth);
        var range = range(from,to);
        if (key == null || key.dbType == null || key.dbType.length() > 128 || key.sqlTemplate == null
                || key.sqlTemplate.isEmpty() || key.sqlTemplate.length() > 65536) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return store.read(c -> TraceQuery.samples(c, range.from, range.to, key.dbType, key.sqlTemplate, 10));
    }

    private record Range(long from, long to) {
        long step(int intervalSec) {
            return Math.max(1000L * intervalSec, 1 + (to-from-1)/120);
        }
    }

    private static Range range(Long from, Long to) {
        long end = to == null ? System.currentTimeMillis() : to;
        long start = from == null ? Math.max(0,end-900_000L) : from;
        if (start < 0 || end <= start) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid time range");
        return new Range(start,end);
    }
}
