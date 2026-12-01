public final class AgentSmoke {
    public static void main(String[] args) throws Exception {
        if ("missing".equals(args[0])) {
            try {
                Class.forName("io.jvmscope.bootstrap.Spy", false, null);
                throw new AssertionError("Incomplete options should disable startup before Spy is installed");
            } catch (ClassNotFoundException expected) {}
        } else {
            Class<?> spy = Class.forName("io.jvmscope.bootstrap.Spy", false, null);
            Object handler = spy.getField("HANDLER").get(null);
            boolean enabled = handler != spy.getField("NOOP").get(null);
            if (enabled != Boolean.parseBoolean(args[0])) throw new AssertionError("Unexpected agent state");
            if (enabled) {
                ClassLoader core = handler.getClass().getClassLoader();
                if (core == null || core == AgentSmoke.class.getClassLoader()) throw new AssertionError("Core is not isolated");
            }
        }
        try {
            Class.forName("io.jvmscope.core.Bootstrap");
            throw new AssertionError("Application can see agent-core");
        } catch (ClassNotFoundException expected) {}
        System.out.println("Agent smoke passed (" + args[0] + ")");
    }
}
