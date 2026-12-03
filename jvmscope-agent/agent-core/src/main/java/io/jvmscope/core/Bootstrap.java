package io.jvmscope.core;

import io.jvmscope.bootstrap.Spy;
import io.jvmscope.core.plugin.DbPlugin;
import io.jvmscope.core.plugin.EntryPlugin;
import io.jvmscope.core.plugin.Plugin;
import io.jvmscope.core.plugin.PropagationPlugin;
import io.jvmscope.report.GrpcReporter;
import java.lang.instrument.Instrumentation;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class Bootstrap implements Spy.Handler {
    private final RequestCollector collector;
    private final Map<String, EntryPlugin> entries = new ConcurrentHashMap<>();
    private final Map<String, DbPlugin> databases = new ConcurrentHashMap<>();
    private final Set<String> propagators = ConcurrentHashMap.newKeySet();

    private Bootstrap(double budgetPercent) {
        collector = new RequestCollector(budgetPercent);
    }

    public static void start(Map<String, String> options, Instrumentation instrumentation) {
        start(options, instrumentation, false);
    }

    public static void start(Map<String, String> options, Instrumentation instrumentation, boolean attached) {
        boolean enabled = flag(options, "enabled", true);
        boolean tls = flag(options, "tls", false);
        Bootstrap runtime = new Bootstrap(Double.parseDouble(options.getOrDefault("overhead_budget_pct", "5")));
        BusinessMethods methods = new BusinessMethods(instrumentation);
        Spy.HANDLER = Spy.NOOP;
        PluginInstaller installer = new PluginInstaller(instrumentation, attached, id -> {
            runtime.entries.remove(id);
            runtime.databases.remove(id);
            runtime.propagators.remove(id);
        });
        try {
            for (Plugin plugin : ServiceLoader.load(Plugin.class, Bootstrap.class.getClassLoader())) {
                if (!flag(options, "plugin." + plugin.id() + ".enabled", true)) continue;
                if (plugin instanceof EntryPlugin) runtime.entries.put(plugin.id(), (EntryPlugin) plugin);
                if (plugin instanceof DbPlugin) runtime.databases.put(plugin.id(), (DbPlugin) plugin);
                if (plugin instanceof PropagationPlugin) runtime.propagators.add(plugin.id());
                installer.add(plugin);
            }
            installer.activate(() -> {
                long readyMs = System.currentTimeMillis();
                long readyNanos = System.nanoTime();
                Spy.HANDLER = enabled ? runtime : Spy.NOOP;
                GrpcReporter.start(options.get("server"), options.get("app"), options.get("token"),
                        options.get("instance"), tls, options.get("tls_ca"), enabled, config -> {
                            boolean installed = methods.configure(config);
                            runtime.collector.config = config.getTraceMethods() && !installed
                                    ? config.toBuilder().setTraceMethods(false).build() : config;
                            Spy.HANDLER = config.getEnabled() ? runtime : Spy.NOOP;
                        }, batch -> {
                            runtime.collector.sampling.adjust();
                            runtime.collector.window.drain(batch);
                        }, readyMs, readyNanos);
            });
        } catch (RuntimeException | Error failure) {
            Spy.HANDLER = Spy.NOOP;
            installer.rollback(failure);
            throw failure;
        }
    }

    private static boolean flag(Map<String, String> options, String key, boolean fallback) {
        String value = options.get(key);
        if (value == null) return fallback;
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException("Invalid boolean option " + key);
    }

    public Spy.Scope enter(String plugin, Object request, Object response) {
        EntryPlugin entry = entries.get(plugin);
        return entry == null ? null : collector.enter(entry, request);
    }

    public Spy.Scope sqlEnter(String plugin, Object statement, String sql, boolean batch) {
        DbPlugin database = databases.get(plugin);
        return database == null ? null : collector.sqlEnter(database, statement, sql, batch);
    }

    public Object wrap(String plugin, Object task, Class<?> type) {
        return propagators.contains(plugin) ? collector.wrap(task, type) : task;
    }

    public Spy.MethodScope methodEnter(String method, String descriptor) {
        return collector.methodEnter(method, descriptor);
    }
}
