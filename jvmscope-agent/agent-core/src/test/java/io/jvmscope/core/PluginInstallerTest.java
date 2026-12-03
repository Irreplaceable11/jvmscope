package io.jvmscope.core;

import io.jvmscope.core.plugin.InstrumentationPoint;
import io.jvmscope.core.plugin.Plugin;
import io.jvmscope.core.plugin.PropagationPlugin;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.lang.reflect.Proxy;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.*;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.ClassFileLocator;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static org.junit.Assert.*;

public class PluginInstallerTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    public static class Target { public int value() { return 1; } }
    public static class Child extends Target {}
    public static class Hooks {
        @Advice.OnMethodExit public static void exit(@Advice.Return(readOnly=false) int result) { result++; }
    }
    public static class InvalidHooks {
        @Advice.OnMethodEnter public static void enter(@Advice.Argument(9) int missing) {}
    }
    private static final String NAME = Target.class.getName();
    private static Plugin plugin(Class<?> hooks) {
        return new Plugin() {
            public String id() { return "fixture"; }
            public List<InstrumentationPoint> points() {
                return Collections.singletonList(new InstrumentationPoint(NAME,named("value"),hooks));
            }
        };
    }

    private static final class Loader extends ClassLoader {
        Loader() { super(Target.class.getClassLoader()); }
        Class<?> define(byte[] bytes) { return defineClass(NAME, bytes, 0, bytes.length); }
        @Override public boolean equals(Object other) { return other instanceof Loader; }
        @Override public int hashCode() { return 1; }
    }

    /** The JVM seam controls enumeration/acceptance. The actual Byte Buddy transformer produces the bytes. */
    private static final class VM {
        final List<ClassFileTransformer> transformers = new ArrayList<>();
        final List<Class<?>> loaded = new ArrayList<>();
        final Map<Class<?>,byte[]> bodies = new IdentityHashMap<>();
        final byte[] original = ClassFileLocator.ForClassLoader.read(Target.class);
        final Class<?> first = new Loader().define(original);
        final Class<?> second = new Loader().define(original);
        Class<?> unmodifiable, omitCallback, rejected;
        boolean revealSecond, capable;
        int scans;
        final CountDownLatch enumerated = new CountDownLatch(1);
        final Instrumentation api = (Instrumentation) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{Instrumentation.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "isRetransformClassesSupported": return true;
                        case "addTransformer":
                            capable = args.length == 2 && Boolean.TRUE.equals(args[1]);
                            transformers.add((ClassFileTransformer) args[0]);
                            return null;
                        case "removeTransformer": return transformers.remove(args[0]);
                        case "getAllLoadedClasses":
                            enumerated.countDown();
                            if (++scans == 2 && revealSecond) loaded.add(second);
                            return loaded.toArray(new Class<?>[0]);
                        case "isModifiableClass": return args[0] != unmodifiable;
                        case "retransformClasses":
                            for (Class<?> type : (Class<?>[])args[0]) {
                                if (type == rejected) throw new UnmodifiableClassException(type.getName());
                                if (type != omitCallback) bodies.put(type, transform(type));
                            }
                            return null;
                        default: throw new AssertionError(method);
                    }
                });
        VM() { loaded.add(first); }

        byte[] transform(Class<?> type) throws Exception { return transform(type, true); }

        byte[] transform(Class<?> type, boolean redefined) throws Exception {
            byte[] bytes = original;
            for (ClassFileTransformer transformer : transformers) {
                try {
                    byte[] output = transformer.transform(type.getClassLoader(), NAME.replace('.','/'), redefined ? type : null,
                            type.getProtectionDomain(),bytes);
                    if (output != null) bytes = output;
                } catch (IllegalStateException failedAdvice) {
                    // The Instrumentation API continues the transformer chain on a transformer exception.
                }
            }
            return bytes;
        }

        int result(Class<?> type) throws Exception {
            Class<?> current = new Loader().define(bodies.getOrDefault(type,original));
            return (Integer) current.getMethod("value").invoke(current.getDeclaredConstructor().newInstance());
        }
    }

    @Test public void scansAgainAndVerifiesSameNameInDistinctDefiningLoaders() throws Exception {
        VM vm = new VM();
        vm.revealSecond = true;
        PluginInstaller installer = new PluginInstaller(vm.api, true, id -> fail(id));
        installer.add(plugin(Hooks.class));
        AtomicBoolean published = new AtomicBoolean();
        installer.activate(() -> published.set(true));
        assertTrue(vm.capable);
        assertTrue(published.get());
        assertEquals(2,vm.result(vm.first));
        assertEquals(2,vm.result(vm.second));
        assertEquals(1,vm.transformers.size());
    }

    @Test public void premainDisablesOnlyPropagationIfLoadedTargetCannotBeWoven() {
        VM vm = new VM();
        vm.unmodifiable = vm.first;
        List<String> disabled = new ArrayList<>();
        PluginInstaller installer = new PluginInstaller(vm.api, false, disabled::add);
        installer.add(new PropagationPlugin() {
            public String id() { return "tasks"; }
            public List<InstrumentationPoint> points() { return plugin(Hooks.class).points(); }
        });
        AtomicBoolean published = new AtomicBoolean();
        installer.activate(() -> published.set(true));
        assertTrue(published.get());
        assertEquals(Collections.singletonList("tasks"), disabled);
    }

    @Test public void abortsForUnmodifiableMissedAndJvmRejectedTargetsThenCanRetry() throws Exception {
        for (int mode=0; mode<3; mode++) {
            VM vm = new VM();
            vm.loaded.add(vm.second);
            if (mode==0) vm.unmodifiable=vm.second;
            if (mode==1) vm.omitCallback=vm.second;
            if (mode==2) vm.rejected=vm.second;
            PluginInstaller installer = new PluginInstaller(vm.api,true,id -> fail(id));
            installer.add(plugin(Hooks.class));
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> installer.activate(() -> fail("published incomplete installation")));
            assertTrue(error.getMessage(),error.getMessage().contains(NAME));
            installer.rollback(error);
            assertEquals(0,vm.transformers.size());
            assertEquals(1,vm.result(vm.first));
            vm.unmodifiable = vm.omitCallback = vm.rejected = null;
            PluginInstaller retry = new PluginInstaller(vm.api,true,id -> fail(id));
            retry.add(plugin(Hooks.class));
            retry.activate(() -> {});
            assertEquals(2,vm.result(vm.first));
            assertEquals(2,vm.result(vm.second));
        }
    }

    @Test public void byteBuddyErrorBeforeReadyFailsAttachAndFutureErrorDisablesOnlyItsPlugin() throws Exception {
        VM vm = new VM();
        List<String> disabled = new ArrayList<>();
        PluginInstaller attached = new PluginInstaller(vm.api,true,disabled::add);
        attached.add(plugin(InvalidHooks.class));
        IllegalStateException error = assertThrows(IllegalStateException.class,() -> attached.activate(() -> fail()));
        assertNotNull(error.getCause());
        attached.rollback(error);
        assertTrue(disabled.isEmpty());
        for (boolean lateAttach : new boolean[]{false,true}) {
            VM fresh = new VM();
            fresh.loaded.clear();
            PluginInstaller live = new PluginInstaller(fresh.api,lateAttach,disabled::add);
            live.add(plugin(InvalidHooks.class));
            live.add(new Plugin() {
                public String id() { return "healthy"; }
                public List<InstrumentationPoint> points() { return plugin(Hooks.class).points(); }
            });
            live.activate(() -> {});
            assertEquals(lateAttach,fresh.capable);
            assertEquals(lateAttach ? 1 : 0,fresh.scans);
            fresh.bodies.put(fresh.first,fresh.transform(fresh.first,false));
            fresh.bodies.put(fresh.second,fresh.transform(fresh.second,false));
            assertEquals(2,fresh.result(fresh.first));
            assertEquals(2,fresh.result(fresh.second));
            assertEquals(Collections.singletonList("fixture"),disabled);
            disabled.clear();
        }
    }

    @Test public void failureOfAConcurrentFirstLoadPreventsPublication() throws Exception {
        VM vm = new VM();
        vm.loaded.clear();
        CountDownLatch transforming = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        PluginInstaller installer = new PluginInstaller(vm.api,true,id -> fail(id));
        installer.add(new Plugin() {
            public String id() { return "loading"; }
            public List<InstrumentationPoint> points() {
                return Collections.singletonList(new InstrumentationPoint(NAME,method -> {
                    if (!method.getName().equals("value")) return false;
                    transforming.countDown();
                    try { if (!release.await(5,TimeUnit.SECONDS)) throw new AssertionError("No release"); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                    return true;
                },InvalidHooks.class));
            }
        });
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<byte[]> load = workers.submit(() -> vm.transform(vm.first,false));
            assertTrue(transforming.await(5,TimeUnit.SECONDS));
            Future<?> installation = workers.submit(() -> installer.activate(() -> fail("published incomplete installation")));
            assertTrue(vm.enumerated.await(5,TimeUnit.SECONDS));
            release.countDown();
            ExecutionException error = assertThrows(ExecutionException.class,() -> installation.get(5,TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof IllegalStateException);
            load.get(5,TimeUnit.SECONDS);
            installer.rollback(error.getCause());
            assertTrue(vm.transformers.isEmpty());
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    /** Runs in a disposable JVM so the assertions exercise the real retransformation/verification boundary. */
    public static class Harness {
        private static Instrumentation jvm;
        public static void premain(String options, Instrumentation instrumentation) { jvm = instrumentation; }

        public static void main(String[] args) {
            Target alreadyCreated = new Target();
            Child inherited = new Child();
            PluginInstaller invalid = new PluginInstaller(jvm,true,id -> fail(id));
            invalid.add(plugin(InvalidHooks.class));
            IllegalStateException error = assertThrows(IllegalStateException.class,() -> invalid.activate(() -> fail()));
            invalid.rollback(error);
            assertEquals(0,error.getSuppressed().length);
            assertEquals(1,alreadyCreated.value());
            PluginInstaller mismatch = new PluginInstaller(jvm,true,id -> fail(id));
            mismatch.add(new Plugin() {
                public String id() { return "incompatible"; }
                public List<InstrumentationPoint> points() {
                    return Collections.singletonList(new InstrumentationPoint(NAME,named("missingMethod"),Hooks.class));
                }
            });
            IllegalStateException missing = assertThrows(IllegalStateException.class,() -> mismatch.activate(() -> fail()));
            mismatch.rollback(missing);
            assertEquals(1,alreadyCreated.value());
            PluginInstaller retry = new PluginInstaller(jvm,true,id -> fail(id));
            retry.add(new Plugin() {
                public String id() { return "compatible"; }
                public List<InstrumentationPoint> points() {
                    return Arrays.asList(new InstrumentationPoint(NAME,named("value"),Hooks.class),
                            new InstrumentationPoint(Child.class.getName(),named("value"),Hooks.class));
                }
            });
            retry.activate(() -> {});
            assertEquals(2,alreadyCreated.value());
            assertEquals(2,inherited.value());
        }
    }

    @Test public void realJvmKeepsRunningAfterAdviceFailureAndRetransformsExistingObjectOnRetry() throws Exception {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION,"1.0");
        manifest.getMainAttributes().putValue("Premain-Class",Harness.class.getName());
        manifest.getMainAttributes().putValue("Can-Retransform-Classes","true");
        File agent = temporary.newFile("test-agent.jar");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(agent.toPath()),manifest)) {
            jar.putNextEntry(new JarEntry(Harness.class.getName().replace('.','/') + ".class"));
            jar.write(ClassFileLocator.ForClassLoader.read(Harness.class));
            jar.closeEntry();
        }
        File log = temporary.newFile("harness.log");
        String java = Paths.get(System.getProperty("java.home"),"bin",File.separatorChar == '\\' ? "java.exe" : "java").toString();
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process child = new ProcessBuilder(java,"-javaagent:" + agent,"-cp",classPath,Harness.class.getName())
                .redirectErrorStream(true).redirectOutput(log).start();
        try {
            assertTrue("Timed out waiting for test JVM", child.waitFor(30,TimeUnit.SECONDS));
            assertEquals(new String(Files.readAllBytes(log.toPath()),StandardCharsets.UTF_8),0,child.exitValue());
        } finally { child.destroyForcibly(); }
    }
}
