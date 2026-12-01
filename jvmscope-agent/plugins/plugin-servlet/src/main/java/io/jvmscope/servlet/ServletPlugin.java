package io.jvmscope.servlet;

import io.jvmscope.core.plugin.EntryPlugin;
import io.jvmscope.core.plugin.InstrumentationPoint;
import io.jvmscope.proto.v1.AgentConfig;
import io.jvmscope.proto.v1.RequestRecord;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.util.*;
import java.util.regex.Pattern;

import static net.bytebuddy.matcher.ElementMatchers.*;

abstract class ServletPlugin implements EntryPlugin {
    private static final String SPRING = "org.springframework.web.servlet.HandlerMapping.";
    private static final Pattern NUMBER = Pattern.compile("[0-9]+");
    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]{16,}");
    private static final Pattern UUID = Pattern.compile("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");
    private final String namespace;
    private final List<InstrumentationPoint> points;

    ServletPlugin(String namespace, Class<?> advice) {
        this.namespace = namespace;
        String servlet = namespace + ".servlet.";
        ElementMatcher.Junction<MethodDescription> service = named("service").and(takesArguments(2))
                .and(takesArgument(0, named(servlet + "ServletRequest")))
                .and(takesArgument(1, named(servlet + "ServletResponse")));
        points = Collections.singletonList(new InstrumentationPoint(servlet + "http.HttpServlet", service, advice));
    }

    private final ClassValue<Access> requests = new ClassValue<Access>() {
        protected Access computeValue(Class<?> request) {
            try {
                Class<?> api = Class.forName(namespace + ".servlet.http.HttpServletRequest", false, request.getClassLoader());
                return new Access(api);
            } catch (ReflectiveOperationException failure) { throw new IllegalArgumentException(failure); }
        }
    };

    private static final class Access {
        final Class<?> api;
        final Method method, uri, attribute, contentType, encoding, remote, query, parameters, dispatcherType;
        Access(Class<?> api) throws ReflectiveOperationException {
            this.api = api;
            method = api.getMethod("getMethod");
            uri = api.getMethod("getRequestURI");
            attribute = api.getMethod("getAttribute", String.class);
            contentType = api.getMethod("getContentType");
            encoding = api.getMethod("getCharacterEncoding");
            remote = api.getMethod("getRemoteAddr");
            query = api.getMethod("getQueryString");
            parameters = api.getMethod("getParameterMap");
            dispatcherType = api.getMethod("getDispatcherType");
        }
    }

    private final ClassValue<Constructor<?>> wrappers = new ClassValue<Constructor<?>>() {
        protected Constructor<?> computeValue(Class<?> api) {
            try { return WrapperFactory.constructor(api, namespace); }
            catch (ReflectiveOperationException failure) { throw new IllegalArgumentException(failure); }
        }
    };

    private final ClassValue<Method> statuses = new ClassValue<Method>() {
        protected Method computeValue(Class<?> response) {
            try {
                return Class.forName(namespace + ".servlet.http.HttpServletResponse", false, response.getClassLoader()).getMethod("getStatus");
            } catch (ReflectiveOperationException failure) { throw new IllegalArgumentException(failure); }
        }
    };

    public String id() { return "servlet-" + namespace; }
    public List<InstrumentationPoint> points() { return points; }

    private static Object read(Method method, Object receiver, Object... args) {
        try { return method.invoke(receiver, args); } catch (ReflectiveOperationException | RuntimeException ignored) { return null; }
    }

    private static String string(Object value) { return value == null ? "" : String.valueOf(value); }
    private static String limit(String value, int length) { return value.substring(0, Math.min(value.length(), length)); }
    public String method(Object request) { return limit(string(read(requests.get(request.getClass()).method, request)), 32); }
    public String uri(Object request) { return limit(string(read(requests.get(request.getClass()).uri, request)), 4096); }

    public String route(Object request) {
        Object template = read(requests.get(request.getClass()).attribute, request, SPRING + "bestMatchingPattern");
        if (template != null && !template.toString().isEmpty()) return limit(template.toString(), 2048);
        String[] segments = uri(request).split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            String part = segments[i];
            if (NUMBER.matcher(part).matches()) segments[i] = "{n}";
            else if (UUID.matcher(part).matches()) segments[i] = "{uuid}";
            else if (HEX.matcher(part).matches()) segments[i] = "{hex}";
        }
        return limit(String.join("/", segments), 2048);
    }

    public int status(Object response) {
        Object value = read(statuses.get(response.getClass()), response);
        return value instanceof Integer ? (Integer) value : 0;
    }

    public boolean excluded(Object request, AgentConfig config) {
        // A redispatch may belong to a request that entered before attachment.
        Object dispatch = read(requests.get(request.getClass()).dispatcherType, request);
        if (!(dispatch instanceof Enum) || !"REQUEST".equals(((Enum<?>) dispatch).name())) return true;
        String path = uri(request);
        for (String pattern : config.getExcludePathsList()) {
            if (pattern.endsWith("/**")) {
                String prefix = pattern.substring(0, pattern.length() - 3);
                if (path.equals(prefix) || path.startsWith(prefix + "/")) return true;
            } else if (pattern.equals(path)) return true;
        }
        return false;
    }

    public Object wrap(Object request, AgentConfig config) {
        if (!config.getCaptureBody()) return request;
        Access access = requests.get(request.getClass());
        String mime = mime(access, request);
        boolean multipart = mime.equals("multipart/form-data");
        if (!(multipart || mime.startsWith("text/") || mime.equals("application/json")
                || mime.endsWith("+json") || mime.equals("application/xml") || mime.endsWith("+xml"))) return request;
        try {
            int cap = (int) Math.min(Integer.toUnsignedLong(config.getMaxBodyBytes()), 1_048_576);
            return wrappers.get(access.api).newInstance(request, cap, multipart);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            return request;
        }
    }

    private static String mime(Access access, Object request) {
        String value = string(read(access.contentType, request));
        int params = value.indexOf(';');
        return (params >= 0 ? value.substring(0, params) : value).trim().toLowerCase(Locale.ROOT);
    }

    public void details(RequestRecord.Builder out, Object request, AgentConfig config) {
        Access access = requests.get(request.getClass());
        out.setClientIp(limit(string(read(access.remote, request)), 256));
        Set<String> masked = new HashSet<>();
        for (String key : config.getMaskedKeysList()) masked.add(key.toLowerCase(Locale.ROOT));
        Parameters fields = new Parameters(masked);
        String raw = string(read(access.query, request));
        String encoding = string(read(access.encoding, request));
        if (encoding.isEmpty()) encoding = "UTF-8";
        Map<String, Integer> queryCounts = new HashMap<>();
        fields.query(raw, encoding, queryCounts);
        Map<String, String> form = new LinkedHashMap<>();
        if (mime(access, request).equals("application/x-www-form-urlencoded")) {
            Object params = read(access.parameters, request);
            if (params instanceof Map) {
                for (Map.Entry<?, ?> item : ((Map<?, ?>) params).entrySet()) {
                    if (fields.full()) break;
                    String key = string(item.getKey());
                    if (!(item.getValue() instanceof String[])) continue;
                    String[] values = (String[]) item.getValue();
                    for (int i = queryCounts.getOrDefault(key, 0); i < values.length; i++) {
                        if (!fields.add(form, key, string(values[i]))) break;
                    }
                }
            }
        }
        Map<String, String> path = new LinkedHashMap<>();
        Object variables = read(access.attribute, request, SPRING + "uriTemplateVariables");
        if (variables instanceof Map) fields.copy(path, (Map<?, ?>) variables);
        if (request.getClass().getClassLoader() instanceof WrapperFactory) {
            try {
                Class<?> type = request.getClass();
                out.setBody(string(read(type.getMethod("capturedText"), request)));
                out.setBodyTruncated(Boolean.TRUE.equals(read(type.getMethod("captureTruncated"), request)));
                Object parts = read(type.getMethod("capturedParts"), request);
                if (parts instanceof Map) fields.copy(form, (Map<?, ?>) parts);
            } catch (ReflectiveOperationException ignored) {}
        }
        out.putAllQueryParams(fields.query).putAllFormParams(form).putAllPathParams(path);
    }

    private static final class Parameters {
        final Map<String, String> query = new LinkedHashMap<>();
        final Set<String> masked;
        int count;
        Parameters(Set<String> masked) { this.masked = masked; }
        boolean full() { return count >= 50; }
        void copy(Map<String, String> to, Map<?, ?> source) {
            for (Map.Entry<?, ?> item : source.entrySet()) {
                if (!add(to, string(item.getKey()), string(item.getValue()))) break;
            }
        }
        boolean add(Map<String, String> to, String key, String value) {
            if (full()) return false;
            count++;
            boolean privateValue = masked.contains(key.toLowerCase(Locale.ROOT));
            key = limit(key, 512);
            String previous = to.get(key);
            String next = privateValue ? "***" : limit(value, 512);
            to.put(key, previous == null || privateValue ? next : limit(previous + ", " + next, 512));
            return true;
        }
        void query(String raw, String charset, Map<String, Integer> occurrences) {
            int pos = 0;
            while (pos < raw.length() && !full()) {
                int end = raw.indexOf('&', pos);
                if (end < 0) end = raw.length();
                String pair = raw.substring(pos, pos + Math.min(end - pos, 8192));
                int equal = pair.indexOf('=');
                String key = decode(equal < 0 ? pair : pair.substring(0, equal), charset);
                String value = equal < 0 ? "" : decode(pair.substring(equal + 1), charset);
                if (!key.isEmpty()) {
                    occurrences.put(key, occurrences.getOrDefault(key, 0) + 1);
                    add(query, key, value);
                }
                pos = end + 1;
            }
        }
        private String decode(String value, String charset) {
            try { return URLDecoder.decode(value, charset); }
            catch (IllegalArgumentException | java.io.UnsupportedEncodingException ex) { return value; }
        }
    }
}
