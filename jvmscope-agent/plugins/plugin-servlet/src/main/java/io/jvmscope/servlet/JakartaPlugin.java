package io.jvmscope.servlet;

import io.jvmscope.bootstrap.Spy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

public final class JakartaPlugin extends ServletPlugin {
    public JakartaPlugin() { super("jakarta", Hooks.class); }

    public static final class Hooks {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static Object enter(@Advice.Argument(value = 0, readOnly = false, typing = Assigner.Typing.DYNAMIC) Object request,
                                   @Advice.Argument(1) Object response) {
            Object scope = Spy.enter("servlet-jakarta", request, response);
            request = Spy.request(scope, request);
            return scope;
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(@Advice.Enter Object scope, @Advice.Argument(0) Object request,
                                @Advice.Argument(1) Object response, @Advice.Thrown Throwable failure) {
            Spy.exit(scope, request, response, failure);
        }
    }
}
