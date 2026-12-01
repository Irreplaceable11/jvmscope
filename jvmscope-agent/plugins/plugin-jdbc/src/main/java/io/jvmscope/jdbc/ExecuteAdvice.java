package io.jvmscope.jdbc;

import io.jvmscope.bootstrap.Spy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

public final class ExecuteAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static Object enter(@Advice.This Object statement, @Advice.Origin("#t") String owner,
                               @Advice.Origin("#m") String method,
                               @Advice.Argument(value = 0, optional = true) String sql) {
        String plugin = owner.startsWith("org.postgresql.") ? "postgresql" : "mysql";
        return Spy.sqlEnter(plugin, statement, sql, method.endsWith("Batch"));
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter Object scope, @Advice.This Object statement,
                            @Advice.Return(typing = Assigner.Typing.DYNAMIC) Object result, @Advice.Thrown Throwable error) {
        Spy.sqlExit(scope, statement, result, error);
    }
}
