package io.jvmscope.core;

import io.jvmscope.core.plugin.InstrumentationPoint;
import io.jvmscope.core.plugin.Plugin;
import io.jvmscope.core.plugin.PropagationPlugin;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.util.*;
import java.util.function.Consumer;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.utility.JavaModule;

/** Keeps evidence only until activation. Live plugin listeners never pin application class loaders. */
final class PluginInstaller {
    private final Instrumentation instrumentation;
    private final boolean attached;
    private final Consumer<String> disable;
    private final List<Binding> bindings = new ArrayList<>();
    private final Set<String> names = new HashSet<>();
    private boolean ready;
    private volatile boolean aborted;
    private int transforming;
    private IllegalStateException failure;

    PluginInstaller(Instrumentation instrumentation, boolean attached, Consumer<String> disable) {
        this.instrumentation = instrumentation;
        this.attached = attached;
        this.disable = disable;
        if (attached && !instrumentation.isRetransformClassesSupported())
            throw new IllegalStateException("JVM does not support class retransformation");
    }

    void add(Plugin plugin) {
        Binding binding = new Binding(plugin);
        if (!attached && binding.retransform && !instrumentation.isRetransformClassesSupported()) {
            disable.accept(binding.id);
            System.err.println("[jvmscope] Disabled " + binding.id + ": JVM does not support retransformation");
            return;
        }
        AgentBuilder builder = new AgentBuilder.Default().disableClassFormatChanges().with(binding);
        if (plugin instanceof PropagationPlugin) builder = builder.ignore(net.bytebuddy.matcher.ElementMatchers.none());
        if (binding.retransform) builder = builder.with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION);
        builder = builder.type((type, loader, module, previous, domain) ->
                !aborted && !binding.disabled && binding.points.containsKey(type.getName()))
                .transform((type, description, loader, module, domain) -> {
                    for (InstrumentationPoint p : binding.points.get(description.getName())) {
                        if (description.getDeclaredMethods().filter(p.methods).isEmpty()
                                && !binding.inheritsTargetMethod(description, p)) {
                            throw new IllegalStateException("No method matches Advice " + p.advice.getName());
                        }
                        type = type.visit(Advice.to(p.advice).on(p.methods));
                    }
                    return type;
                });
        // Register before enumerating. Explicit retransformation exposes JVM failures and skipped classes.
        binding.transformer = builder.makeRaw();
        instrumentation.addTransformer(binding.transformer, binding.retransform);
        bindings.add(binding);
        if (binding.retransform) names.addAll(binding.points.keySet());
    }

    void activate(Runnable publish) {
        if (!names.isEmpty()) retransformLoaded();
        synchronized (this) {
            while (transforming != 0 && failure == null) {
                try { wait(); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting for transformations", e);
                }
            }
            checkFailure();
            publish.run();
            ready = true;
            for (Binding binding : bindings) binding.woven.clear();
        }
    }

    private void retransformLoaded() {
        Set<Class<?>> checked = Collections.newSetFromMap(new IdentityHashMap<Class<?>, Boolean>());
        boolean found;
        do {
            found = false;
            for (Class<?> type : instrumentation.getAllLoadedClasses()) {
                if (!names.contains(type.getName()) || !checked.add(type)) continue;
                synchronized (this) { checkFailure(); }
                try { retransform(type); }
                catch (IllegalStateException failure) {
                    if (attached) throw failure;
                    for (Binding binding : bindings) {
                        if (binding.retransform) binding.onError(type.getName(), type.getClassLoader(), null, true, failure);
                    }
                }
                found = true;
            }
        } while (found);
    }

    private void retransform(Class<?> type) {
        String target = identify(type.getName(), type.getClassLoader());
        if (!instrumentation.isModifiableClass(type))
            throw new IllegalStateException("Unmodifiable target " + target);
        try { instrumentation.retransformClasses(type); }
        catch (UnmodifiableClassException | RuntimeException | LinkageError e) {
            throw new IllegalStateException("JVM could not retransform " + target, e);
        }
        synchronized (this) {
            checkFailure();
            for (Binding binding : bindings) {
                if (binding.retransform && !binding.disabled && binding.points.containsKey(type.getName()) && !binding.wove(type))
                    throw new IllegalStateException(binding.id + " did not transform " + target);
            }
        }
    }

    private void checkFailure() { if (failure != null) throw failure; }

    void rollback(Throwable cause) {
        synchronized (this) { aborted = true; }
        for (Binding binding : bindings) {
            try {
                if (!instrumentation.removeTransformer(binding.transformer))
                    cause.addSuppressed(new IllegalStateException("Could not remove transformer for " + binding.id));
            } catch (Throwable e) { cause.addSuppressed(e); }
        }
        // A transformer can still be called after removeTransformer returns. aborted rejects any new match.
        synchronized (this) {
            while (transforming > 0) {
                try { wait(); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    cause.addSuppressed(e);
                    break;
                }
            }
        }
        try {
            if (!names.isEmpty()) {
                for (Class<?> type : instrumentation.getAllLoadedClasses()) {
                    boolean woven;
                    synchronized (this) { woven = bindings.stream().anyMatch(binding -> binding.retransform && binding.wove(type)); }
                    if (woven) {
                        try { instrumentation.retransformClasses(type); }
                        catch (Throwable e) { cause.addSuppressed(e); }
                    }
                }
            }
        } catch (Throwable e) { cause.addSuppressed(e); }
        synchronized (this) {
            for (Binding binding : bindings) binding.woven.clear();
        }
    }

    private static String identify(String name, ClassLoader loader) {
        return name + " (loader " + (loader == null ? "bootstrap" :
                loader.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(loader))) + ")";
    }

    private final class Binding extends AgentBuilder.Listener.Adapter {
        final String id;
        final boolean retransform;
        final Map<String, List<InstrumentationPoint>> points = new HashMap<>();
        final Map<ClassLoader, Set<String>> woven = new IdentityHashMap<>();
        ClassFileTransformer transformer;
        volatile boolean disabled;

        Binding(Plugin plugin) {
            id = plugin.id();
            retransform = attached || plugin instanceof PropagationPlugin;
            for (InstrumentationPoint point : plugin.points())
                points.computeIfAbsent(point.className, unused -> new ArrayList<>()).add(point);
        }

        boolean wove(Class<?> type) {
            Set<String> classes = woven.get(type.getClassLoader());
            return classes != null && classes.contains(type.getName());
        }

        // Some driver subclasses inherit all execute methods from an independently instrumented base class.
        boolean inheritsTargetMethod(TypeDescription type, InstrumentationPoint point) {
            for (TypeDescription.Generic parent = type.getSuperClass(); parent != null; parent = parent.getSuperClass()) {
                TypeDescription base = parent.asErasure();
                List<InstrumentationPoint> inherited = points.get(base.getName());
                if (inherited == null) continue;
                for (MethodDescription method : base.getDeclaredMethods().filter(point.methods)) {
                    for (InstrumentationPoint hook : inherited) if (hook.methods.matches(method)) return true;
                }
            }
            return false;
        }

        @Override public void onDiscovery(String type, ClassLoader loader, JavaModule module, boolean loaded) {
            if (!points.containsKey(type)) return;
            synchronized (PluginInstaller.this) { transforming++; }
        }

        @Override public void onComplete(String type, ClassLoader loader, JavaModule module, boolean loaded) {
            if (!points.containsKey(type)) return;
            synchronized (PluginInstaller.this) {
                transforming--;
                if (transforming == 0) PluginInstaller.this.notifyAll();
            }
        }

        @Override public void onTransformation(TypeDescription type, ClassLoader loader, JavaModule module,
                                               boolean loaded, DynamicType result) {
            synchronized (PluginInstaller.this) {
                if (!ready) woven.computeIfAbsent(loader, unused -> new HashSet<>()).add(type.getName());
            }
        }

        @Override public void onIgnored(TypeDescription type, ClassLoader loader, JavaModule module, boolean loaded) {
            if (points.containsKey(type.getName()) && !disabled && !aborted)
                onError(type.getName(), loader, module, loaded, new IllegalStateException("Matched target was ignored"));
        }

        @Override public void onError(String name, ClassLoader loader, JavaModule module, boolean loaded, Throwable error) {
            if (!points.containsKey(name)) return;
            synchronized (PluginInstaller.this) {
                if (aborted || disabled) return;
                String message = id + " failed to transform " + identify(name, loader);
                if (attached && !ready) {
                    if (failure == null) failure = new IllegalStateException(message, error);
                } else {
                    disabled = true;
                    disable.accept(id);
                }
                System.err.println("[jvmscope] " + message + ": " + error);
                PluginInstaller.this.notifyAll();
            }
        }
    }
}
