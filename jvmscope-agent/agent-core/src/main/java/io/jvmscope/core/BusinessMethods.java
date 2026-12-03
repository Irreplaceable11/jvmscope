package io.jvmscope.core;

import io.jvmscope.bootstrap.Spy;
import io.jvmscope.proto.v1.AgentConfig;
import java.lang.instrument.Instrumentation;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.agent.builder.ResettableClassFileTransformer;
import net.bytebuddy.asm.Advice;
import static net.bytebuddy.matcher.ElementMatchers.*;

/** Changes only the business transformer when the server changes the package selection. */
final class BusinessMethods {
    private final Instrumentation instrumentation;
    private ResettableClassFileTransformer transformer;
    private Set<String> packages = Collections.emptySet();

    BusinessMethods(Instrumentation instrumentation) { this.instrumentation = instrumentation; }

    boolean configure(AgentConfig config) {
        Set<String> next = new HashSet<>();
        if (config.getEnabled() && config.getTraceMethods())
            for (String pkg : config.getMethodPackagesList()) if (!pkg.isEmpty()) next.add(pkg + ".");
        if (next.equals(packages)) return transformer != null;
        try {
            if (transformer != null) {
                transformer.reset(instrumentation, AgentBuilder.RedefinitionStrategy.RETRANSFORMATION);
                transformer = null;
                packages = Collections.emptySet();
            }
            if (!next.isEmpty()) {
                transformer = new AgentBuilder.Default().disableClassFormatChanges()
                        // This hook receives the actual class-file buffer, including on retransformation.
                        .with((AgentBuilder.TypeStrategy) (type, byteBuddy, locator, names, loader, module, domain) -> {
                            Set<String> accessors = FieldAccessors.find(locator, type.getName());
                            return AgentBuilder.TypeStrategy.Default.REDEFINE_FROZEN
                                    .builder(type, byteBuddy, locator, names, loader, module, domain)
                                    .visit(Advice.to(Timing.class).on(isMethod()
                                            .and(not(isAbstract().or(isNative()).or(isBridge())))
                                            .and(m -> !accessors.contains(m.getInternalName() + m.getDescriptor()))));
                        })
                        .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                        .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
                        .type((type, loader, module, existing, domain) -> {
                            if (loader == null || loader == BusinessMethods.class.getClassLoader()) return false;
                            String name = type.getName();
                            if (name.startsWith("io.jvmscope.launcher.") || name.contains("$$")) return false;
                            for (String prefix : next) if (name.startsWith(prefix)) return true;
                            return false;
                        })
                        .transform((builder, type, loader, module, domain) -> builder)
                        .installOn(instrumentation);
            }
            packages = next;
        } catch (RuntimeException | LinkageError failure) {
            System.err.println("[jvmscope] Business method instrumentation failed: " + failure);
            return false;
        }
        return transformer != null;
    }

    public static final class Timing {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static Spy.MethodScope enter(@Advice.Origin("#t.#m") String name, @Advice.Origin("#d") String desc) {
            return Spy.methodEnter(name, desc);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(@Advice.Enter Spy.MethodScope scope, @Advice.Thrown Throwable error) {
            if (scope != null) scope.finish(error != null);
        }
    }
}
