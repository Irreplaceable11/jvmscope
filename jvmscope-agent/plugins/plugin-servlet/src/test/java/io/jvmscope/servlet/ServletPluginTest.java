package io.jvmscope.servlet;

import io.jvmscope.proto.v1.AgentConfig;
import io.jvmscope.proto.v1.RequestRecord;
import java.io.*;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ServletPluginTest {
    private static final AgentConfig CONFIG = AgentConfig.newBuilder().setCaptureBody(true)
            .setMaxBodyBytes(4).addMaskedKeys("password").addExcludePaths("/actuator/**").build();

    private static Object request(Class<?> api, Map<String, Object> methods) {
        return Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, (proxy, method, args) -> {
            if (method.getName().equals("getAttribute")) return methods.get(args[0]);
            Object value = methods.get(method.getName());
            if (value instanceof java.util.function.Supplier) return ((java.util.function.Supplier<?>) value).get();
            return value;
        });
    }

    @Test void byteCaptureUsesTheContainersNamespaceAndNeverCutsTheBusinessStream() throws Exception {
        byte[] body = "éé456".getBytes(StandardCharsets.UTF_8);
        AtomicInteger opened = new AtomicInteger();
        for (ServletPlugin plugin : Arrays.asList(new JavaxPlugin(), new JakartaPlugin())) {
            boolean legacy = plugin instanceof JavaxPlugin;
            Class<?> api = legacy ? javax.servlet.http.HttpServletRequest.class : jakarta.servlet.http.HttpServletRequest.class;
            Map<String, Object> methods = new HashMap<>();
            methods.put("getContentType", "application/json; charset=UTF-8");
            methods.put("getCharacterEncoding", "UTF-8");
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            methods.put("getInputStream", (java.util.function.Supplier<Object>) () -> {
                opened.incrementAndGet();
                if (legacy) return new javax.servlet.ServletInputStream() {
                    public int read() { return input.read(); }
                    public boolean isReady() { return true; }
                    public boolean isFinished() { return input.available() == 0; }
                    public void setReadListener(javax.servlet.ReadListener listener) {}
                };
                return new jakarta.servlet.ServletInputStream() {
                    public int read() { return input.read(); }
                    public boolean isReady() { return true; }
                    public boolean isFinished() { return input.available() == 0; }
                    public void setReadListener(jakarta.servlet.ReadListener listener) {}
                };
            });
            Object original = request(api, methods);
            assertSame(original, plugin.wrap(original, CONFIG.toBuilder().setCaptureBody(false).build()));
            int before = opened.get();
            Object wrapped = plugin.wrap(original, CONFIG);
            assertTrue(api.isInstance(wrapped));
            assertNotSame(original, wrapped);
            assertNotSame(original.getClass().getClassLoader(), wrapped.getClass().getClassLoader());
            assertEquals(before, opened.get());
            InputStream stream = (InputStream) api.getMethod("getInputStream").invoke(wrapped);
            ByteArrayOutputStream actual = new ByteArrayOutputStream();
            actual.write(stream.read());
            byte[] chunk = new byte[4];
            int read;
            while ((read = stream.read(chunk)) >= 0) actual.write(chunk, 0, read);
            assertArrayEquals(body, actual.toByteArray());
            assertEquals(before + 1, opened.get());
            RequestRecord.Builder record = RequestRecord.newBuilder();
            plugin.details(record, wrapped, CONFIG);
            assertEquals("éé", record.getBody());
            assertTrue(record.getBodyTruncated());
        }
    }

    @Test void readerPreservesTextAndDropsAnIncompleteMultibyteCharacterAtLimit() throws Exception {
        JavaxPlugin plugin = new JavaxPlugin();
        Map<String, Object> methods = new HashMap<>();
        methods.put("getContentType", "text/plain");
        methods.put("getCharacterEncoding", "UTF-8");
        methods.put("getReader", new BufferedReader(new StringReader("订单全文")));
        Object original = request(javax.servlet.http.HttpServletRequest.class, methods);
        javax.servlet.http.HttpServletRequest wrapped = (javax.servlet.http.HttpServletRequest) plugin.wrap(original, CONFIG);
        assertEquals("订单全文", wrapped.getReader().readLine());
        RequestRecord.Builder record = RequestRecord.newBuilder();
        plugin.details(record, wrapped, CONFIG);
        assertEquals("订", record.getBody());
        assertTrue(record.getBodyTruncated());
    }

    @Test void wrapperLinksAgainstAnIsolatedCopyOfTheContainersApi() throws Exception {
        java.net.URL jar = jakarta.servlet.http.HttpServletRequest.class.getProtectionDomain().getCodeSource().getLocation();
        try (java.net.URLClassLoader container = new java.net.URLClassLoader(new java.net.URL[]{jar},
                ClassLoader.getSystemClassLoader().getParent())) {
            Class<?> api = container.loadClass("jakarta.servlet.http.HttpServletRequest");
            assertNotSame(jakarta.servlet.http.HttpServletRequest.class, api);
            Map<String, Object> methods = new HashMap<>();
            methods.put("getContentType", "application/json");
            methods.put("getReader", new BufferedReader(new StringReader("12345")));
            Object original = request(api, methods);
            JakartaPlugin plugin = new JakartaPlugin();
            Object wrapped = plugin.wrap(original, CONFIG);
            assertNotSame(original, wrapped);
            assertTrue(api.isInstance(wrapped));
            assertThrows(ClassNotFoundException.class,
                    () -> wrapped.getClass().getClassLoader().loadClass("io.jvmscope.core.Bootstrap"));
            assertEquals("12345", ((BufferedReader) api.getMethod("getReader").invoke(wrapped)).readLine());
            RequestRecord.Builder record = RequestRecord.newBuilder();
            plugin.details(record, wrapped, CONFIG);
            assertEquals("1234", record.getBody());
        }
    }

    @Test void distinguishesQueryAndFormMasksSecretsAndUsesTheResolvedRoute() {
        JavaxPlugin plugin = new JavaxPlugin();
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("getContentType", "application/x-www-form-urlencoded");
        attrs.put("getDispatcherType", javax.servlet.DispatcherType.REQUEST);
        attrs.put("getQueryString", "Name=Alice+Smith&Password=hidden");
        attrs.put("getParameterMap", Collections.singletonMap("Name", new String[]{"Alice Smith","from form"}));
        attrs.put("getRequestURI", "/user/42/deadbeefcafefeed");
        attrs.put("org.springframework.web.servlet.HandlerMapping.uriTemplateVariables", Collections.singletonMap("PASSWORD", "hidden"));
        Object original = request(javax.servlet.http.HttpServletRequest.class, attrs);
        assertEquals("/user/{n}/{hex}", plugin.route(original));
        attrs.put("org.springframework.web.servlet.HandlerMapping.bestMatchingPattern", "/user/{id}/{hash}");
        assertEquals("/user/{id}/{hash}", plugin.route(original));
        RequestRecord.Builder record = RequestRecord.newBuilder();
        plugin.details(record, original, CONFIG);
        assertEquals("Alice Smith", record.getQueryParamsOrThrow("Name"));
        assertEquals("from form", record.getFormParamsOrThrow("Name"));
        assertEquals("***", record.getQueryParamsOrThrow("Password"));
        assertEquals("***", record.getPathParamsOrThrow("PASSWORD"));
        attrs.put("getRequestURI", "/actuator/health");
        assertTrue(plugin.excluded(original, CONFIG));
        attrs.put("getRequestURI", "/actuator-other");
        assertFalse(plugin.excluded(original, CONFIG));
        for (javax.servlet.DispatcherType dispatch : javax.servlet.DispatcherType.values()) {
            attrs.put("getDispatcherType", dispatch);
            assertEquals(dispatch != javax.servlet.DispatcherType.REQUEST, plugin.excluded(original, CONFIG));
        }
    }

    @Test void multipartCapturesOnlyMetadataForPartsAccessedByTheApplication() throws Exception {
        JakartaPlugin plugin = new JakartaPlugin();
        Map<String, Object> methods = new HashMap<>();
        methods.put("getContentType", "multipart/form-data; boundary=test");
        jakarta.servlet.http.Part part = (jakarta.servlet.http.Part) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{jakarta.servlet.http.Part.class}, (p, m, a) -> {
                    if (m.getName().equals("getName")) return "file";
                    if (m.getName().equals("getSize")) return 37L;
                    throw new AssertionError("Part payload was accessed");
                });
        methods.put("getPart", part);
        Object request = request(jakarta.servlet.http.HttpServletRequest.class, methods);
        jakarta.servlet.http.HttpServletRequest wrapper = (jakarta.servlet.http.HttpServletRequest) plugin.wrap(request, CONFIG);
        assertSame(part, wrapper.getPart("file"));
        RequestRecord.Builder result = RequestRecord.newBuilder();
        plugin.details(result, wrapper, CONFIG);
        assertEquals("37", result.getFormParamsOrThrow("file"));
        assertEquals("", result.getBody());
    }
}
