package io.jvmscope.bootstrap;

/** The only agent API visible to instrumented application classes. */
public final class Spy {
    public interface Scope {
        void finish(Object request, Object response, Throwable error);
        default Object request(Object original) { return original; }
    }

    public interface Handler {
        Scope enter(String plugin, Object request, Object response);
        Scope sqlEnter(String plugin, Object statement, String sql, boolean batch);
    }

    public static final Handler NOOP = new Handler() {
        public Scope enter(String plugin, Object request, Object response) { return null; }
        public Scope sqlEnter(String plugin, Object statement, String sql, boolean batch) { return null; }
    };
    public static volatile Handler HANDLER = NOOP;

    private Spy() {}

    public static Object enter(String plugin, Object request, Object response) {
        try { return HANDLER.enter(plugin, request, response); }
        catch (Throwable ignored) { return null; }
    }

    public static Object request(Object token, Object original) {
        try { return token == null ? original : ((Scope) token).request(original); }
        catch (Throwable ignored) { return original; }
    }

    public static Object sqlEnter(String plugin, Object statement, String sql, boolean batch) {
        try { return HANDLER.sqlEnter(plugin, statement, sql, batch); }
        catch (Throwable ignored) { return null; }
    }

    // A scope owns its cleanup even if the handler changes during the invocation.
    public static void exit(Object token, Object request, Object response, Throwable error) {
        try {
            if (token != null) ((Scope) token).finish(request, response, error);
        } catch (Throwable ignored) {}
    }

    public static void sqlExit(Object token, Object statement, Object result, Throwable error) {
        exit(token, statement, result, error);
    }
}
