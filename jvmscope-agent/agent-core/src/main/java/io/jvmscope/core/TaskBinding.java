package io.jvmscope.core;

import java.lang.ref.WeakReference;
import java.util.concurrent.Callable;
import java.util.function.*;

/** Each callback captures the shared request handle, including when a different thread completes a future. */
final class TaskBinding<T> {
    private final WeakReference<T> request;
    final int methodId;
    private final ThreadLocal<TaskBinding<T>> local;

    TaskBinding(ThreadLocal<TaskBinding<T>> local, T request) {
        this(local, new WeakReference<>(request), 0);
    }

    private TaskBinding(ThreadLocal<TaskBinding<T>> local, WeakReference<T> request, int methodId) {
        this.request = request;
        this.methodId = methodId;
        this.local = local;
    }

    T get() { return request.get(); }
    void clear() { request.clear(); }
    TaskBinding<T> atMethod(int id) { return new TaskBinding<>(local, request, id); }

    @FunctionalInterface
    private interface Action<V, E extends Throwable> { V call() throws E; }

    private <V, E extends Throwable> V call(Action<V, E> action) throws E {
        TaskBinding<T> previous = local.get();
        if (previous == this) return action.call();
        local.set(this);
        try { return action.call(); }
        finally {
            if (previous == null) local.remove(); else local.set(previous);
        }
    }

    @SuppressWarnings("unchecked")
    Object wrap(Object task, Class<?> type) {
        if (type == Runnable.class)
            return (Runnable) () -> call(() -> { ((Runnable) task).run(); return null; });
        if (type == Callable.class) return (Callable<?>) () -> call(((Callable<?>) task)::call);
        if (type == Supplier.class) return (Supplier<?>) () -> call(((Supplier<?>) task)::get);
        if (type == Function.class) {
            Function<Object, ?> fn = (Function<Object, ?>) task;
            return (Function<Object, ?>) a -> call(() -> fn.apply(a));
        }
        if (type == Consumer.class) {
            Consumer<Object> fn = (Consumer<Object>) task;
            return (Consumer<Object>) a -> call(() -> { fn.accept(a); return null; });
        }
        if (type == BiFunction.class) {
            BiFunction<Object, Object, ?> fn = (BiFunction<Object, Object, ?>) task;
            return (BiFunction<Object, Object, ?>) (a, b) -> call(() -> fn.apply(a, b));
        }
        if (type == BiConsumer.class) {
            BiConsumer<Object, Object> fn = (BiConsumer<Object, Object>) task;
            return (BiConsumer<Object, Object>) (a, b) -> call(() -> { fn.accept(a, b); return null; });
        }
        return task;
    }
}
