package io.jvmscope.attach;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** A separate, local JDK process. The target resolves its own JVMSCOPE_* settings. */
public final class Attach {
    private static final String USAGE = "java -jar jvmscope-attach.jar <pid> [\"server=host:port;app=name;token=...\"]";
    private Attach() {}

    public static void main(String[] args) {
        if (args.length == 1 && "--help".equals(args[0])) {
            System.out.println(USAGE);
            return;
        }
        if (args.length < 1 || args.length > 2 || !args[0].matches("[1-9][0-9]*")) {
            System.err.println(USAGE);
            System.exit(2);
        }
        try {
            Path tool = Paths.get(Attach.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path launcher = tool.resolveSibling("jvmscope-agent.jar").toRealPath();
            if (!Files.isRegularFile(launcher)) throw new IllegalArgumentException("Launcher is not a file: " + launcher);
            try (URLClassLoader toolsJar = toolsJar()) {
                ClassLoader loader = toolsJar == null ? Attach.class.getClassLoader() : toolsJar;
                Class<?> api = Class.forName("com.sun.tools.attach.VirtualMachine", true, loader);
                Method detach = api.getMethod("detach");
                Method load = api.getMethod("loadAgent", String.class, String.class);
                Object target = api.getMethod("attach", String.class).invoke(null, args[0]);
                try {
                    load.invoke(target, launcher.toString(), args.length == 2 ? args[1] : "");
                } finally {
                    detach.invoke(target);
                }
            }
            System.out.println("JvmScope is installed in JVM " + args[0]);
        } catch (Exception failure) {
            Throwable cause = failure instanceof InvocationTargetException ? failure.getCause() : failure;
            if ("com.sun.tools.attach.AgentInitializationException".equals(cause.getClass().getName())) {
                System.err.println("JvmScope initialization failed. See the target JVM's [jvmscope] log for the cause.");
            } else {
                System.err.println("Attach failed: " + cause);
            }
            System.exit(1);
        }
    }

    // A full JDK 8 keeps the Attach API outside the runtime in lib/tools.jar.
    // Later JDKs export the same public API from the jdk.attach module.
    private static URLClassLoader toolsJar() throws IOException {
        if (!"1.8".equals(System.getProperty("java.specification.version"))) return null;
        Path home = Paths.get(System.getProperty("java.home"));
        Path jar = home.resolve("lib/tools.jar");
        if (!Files.isRegularFile(jar)) jar = home.resolve("../lib/tools.jar").normalize();
        if (!Files.isRegularFile(jar)) throw new IOException("Run this tool with a full JDK 8 containing lib/tools.jar");
        return new URLClassLoader(new URL[]{jar.toUri().toURL()}, Attach.class.getClassLoader());
    }
}
