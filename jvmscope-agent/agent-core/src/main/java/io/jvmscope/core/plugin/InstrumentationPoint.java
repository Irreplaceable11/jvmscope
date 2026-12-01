package io.jvmscope.core.plugin;

import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

/** A first-load Advice binding, matched by exact class name. */
public final class InstrumentationPoint {
    public final String className;
    public final ElementMatcher<? super MethodDescription> methods;
    public final Class<?> advice;

    public InstrumentationPoint(String className, ElementMatcher<? super MethodDescription> methods, Class<?> advice) {
        this.className = className;
        this.methods = methods;
        this.advice = advice;
    }
}
