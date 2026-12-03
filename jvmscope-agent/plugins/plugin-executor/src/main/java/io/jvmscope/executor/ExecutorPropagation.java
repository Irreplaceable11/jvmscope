package io.jvmscope.executor;

import io.jvmscope.bootstrap.Spy;
import io.jvmscope.core.plugin.InstrumentationPoint;
import io.jvmscope.core.plugin.PropagationPlugin;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.*;
import net.bytebuddy.ClassFileVersion;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import net.bytebuddy.matcher.ElementMatcher;
import static net.bytebuddy.matcher.ElementMatchers.*;

public final class ExecutorPropagation implements PropagationPlugin {
    public String id() { return "executor"; }

    public List<InstrumentationPoint> points() {
        ElementMatcher.Junction<MethodDescription> taskArgument = takesArgument(0, Runnable.class)
                .or(takesArgument(0, Callable.class));
        ElementMatcher.Junction<MethodDescription> submit = named("submit").and(not(isBridge())).and(taskArgument);
        ElementMatcher.Junction<MethodDescription> async = nameEndsWith("Async").and(isPublic()).and(not(isBridge()));
        ElementMatcher.Junction<MethodDescription> execute = named("execute").and(takesArguments(Runnable.class));
        String futures = "java.util.concurrent.CompletableFuture";
        List<InstrumentationPoint> points = new ArrayList<>(Arrays.asList(
                new InstrumentationPoint("java.util.concurrent.AbstractExecutorService",
                        named("newTaskFor").and(taskArgument), First.class),
                new InstrumentationPoint("java.util.concurrent.ScheduledThreadPoolExecutor", submit.or(execute), First.class),
                new InstrumentationPoint("java.util.concurrent.ForkJoinPool", submit.or(execute), First.class),
                new InstrumentationPoint("org.springframework.core.task.SimpleAsyncTaskExecutor",
                        named("doExecute").and(takesArguments(Runnable.class)), First.class),
                new InstrumentationPoint(futures, async.and(callback(0)), First.class),
                new InstrumentationPoint(futures, async.and(takesArgument(0, CompletionStage.class))
                        .and(callback(1)), Second.class)));
        if (ClassFileVersion.ofThisVm().isAtLeast(ClassFileVersion.JAVA_V21)) {
            points.add(new InstrumentationPoint("java.util.concurrent.ThreadPerTaskExecutor",
                    submit.or(execute), First.class));
            points.add(new InstrumentationPoint("java.lang.ThreadBuilders$VirtualThreadBuilder",
                    named("start").and(takesArguments(Runnable.class)), First.class));
            points.add(new InstrumentationPoint("java.lang.Thread",
                    named("startVirtualThread").and(takesArguments(Runnable.class)), First.class));
        }
        return points;
    }

    private static ElementMatcher.Junction<MethodDescription> callback(int i) {
        return takesArgument(i, Runnable.class).or(takesArgument(i, Supplier.class))
                .or(takesArgument(i, Function.class)).or(takesArgument(i, Consumer.class))
                .or(takesArgument(i, BiFunction.class)).or(takesArgument(i, BiConsumer.class));
    }

    public static class First {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void enter(@Advice.Argument(value = 0, readOnly = false, typing = Assigner.Typing.DYNAMIC) Object task,
                                 @Advice.Origin MethodType signature, @Advice.This(optional = true) Object receiver) {
            // Byte Buddy includes the receiver in an instance method's MethodType.
            if (!(receiver instanceof ForkJoinPool && task instanceof ForkJoinTask))
                task = Spy.wrap("executor", task, signature.parameterType(receiver == null ? 0 : 1));
        }
    }

    public static class Second {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void enter(@Advice.Argument(value = 1, readOnly = false, typing = Assigner.Typing.DYNAMIC) Object task,
                                 @Advice.Origin MethodType signature) {
            task = Spy.wrap("executor", task, signature.parameterType(2));
        }
    }
}
