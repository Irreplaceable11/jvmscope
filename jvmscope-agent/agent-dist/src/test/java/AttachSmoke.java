import java.io.BufferedReader;
import java.io.InputStreamReader;

public class AttachSmoke {
    public static void main(String[] args) throws Exception {
        java.lang.reflect.Method execute = Boolean.getBoolean("fixture.incompatible")
                ? Class.forName("org.postgresql.jdbc.PgStatement").getMethod("execute", String.class) : null;
        BufferedReader commands = new BufferedReader(new InputStreamReader(System.in));
        System.out.println("ready");
        while (commands.readLine() != null) {
            if (execute != null && !Boolean.TRUE.equals(execute.invoke(null, "fixture"))) throw new AssertionError();
            int reporters = 0;
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread.getName().equals("jvmscope-report") && thread.isAlive()) reporters++;
            }
            try {
                Class<?> spy = Class.forName("io.jvmscope.bootstrap.Spy", false, null);
                Object handler = spy.getField("HANDLER").get(null);
                if (handler == spy.getField("NOOP").get(null)) {
                    System.out.println("inactive " + reporters);
                } else {
                    System.out.println("active " + System.identityHashCode(handler) + " " + reporters);
                }
            } catch (ClassNotFoundException expected) {
                System.out.println("absent " + reporters);
            }
        }
    }
}
