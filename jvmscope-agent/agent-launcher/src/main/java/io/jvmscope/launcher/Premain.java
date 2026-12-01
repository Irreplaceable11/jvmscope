package io.jvmscope.launcher;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.jar.JarFile;

public final class Premain {
    private static boolean installed;
    private static JarFile bootstrapJar;

    private Premain() {}

    public static void premain(String args, Instrumentation instrumentation) {
        try {
            install(args, instrumentation, false);
        } catch (Throwable failure) {
            System.err.println("[jvmscope] Startup installation failed: " + failure);
        }
    }

    public static void agentmain(String args, Instrumentation instrumentation) throws Throwable {
        try {
            install(args, instrumentation, true);
        } catch (Throwable failure) {
            System.err.println("[jvmscope] Attach installation failed: " + failure);
            throw failure;
        }
    }

    private static synchronized void install(String args, Instrumentation instrumentation, boolean attached) throws Throwable {
        if (installed) return;
        Map<String, String> options = options(args, System.getenv());
        for (String key : new String[]{"server", "app", "token"}) {
            if (options.getOrDefault(key, "").trim().isEmpty()) throw new IllegalArgumentException("Missing " + key);
        }
        if (attached && !instrumentation.isRetransformClassesSupported()) {
            throw new UnsupportedOperationException("Target JVM does not support retransformation");
        }
        File launcher = new File(Premain.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        File lib = new File(launcher.getParentFile(), "lib");
        File core = new File(lib, "jvmscope-core.jar");
        if (!core.isFile()) throw new java.io.FileNotFoundException(core.toString());
        // A successful append lasts for the target JVM's lifetime, including installation retries.
        if (bootstrapJar == null) {
            JarFile jar = new JarFile(new File(lib, "jvmscope-bootstrap.jar"));
            try {
                instrumentation.appendToBootstrapClassLoaderSearch(jar);
                bootstrapJar = jar;
            } finally {
                if (bootstrapJar == null) jar.close();
            }
        }
        URLClassLoader loader = new URLClassLoader(new URL[]{core.toURI().toURL()}, ClassLoader.getSystemClassLoader().getParent());
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try {
            thread.setContextClassLoader(loader);
            Class.forName("io.jvmscope.core.Bootstrap", true, loader)
                    .getMethod("start", Map.class, Instrumentation.class, boolean.class)
                    .invoke(null, options, instrumentation, attached);
            installed = true;
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        } finally {
            try { thread.setContextClassLoader(previous); }
            finally { if (!installed) loader.close(); }
        }
    }

    static Map<String, String> options(String args, Map<String, String> environment) {
        Map<String, String> values = new HashMap<>();
        if (args != null) {
            for (String option : args.split(";")) {
                if (option.trim().isEmpty()) continue;
                int split = option.indexOf('=');
                if (split <= 0) throw new IllegalArgumentException("Expected key=value");
                values.put(option.substring(0, split).trim(), option.substring(split + 1).trim());
            }
        }
        environment.forEach((key, value) -> {
            if (key.startsWith("JVMSCOPE_")) {
                values.put(key.substring("JVMSCOPE_".length()).toLowerCase(Locale.ROOT), value);
            }
        });
        return values;
    }
}
