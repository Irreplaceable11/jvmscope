package io.jvmscope.jdbc;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Keep optional driver internals local to the class and its defining loader. */
final class DriverAccess {
    private static final ClassValue<DriverAccess> BY_TYPE = new ClassValue<DriverAccess>() {
        @Override protected DriverAccess computeValue(Class<?> type) { return new DriverAccess(); }
    };
    private final ConcurrentHashMap<String, Optional<Field>> fields = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Optional<Method>> methods = new ConcurrentHashMap<>();

    static Object field(Object receiver, String name) {
        if (receiver == null) return null;
        Class<?> type = receiver.getClass();
        Optional<Field> field = BY_TYPE.get(type).fields.computeIfAbsent(name, key -> {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                try {
                    Field member = current.getDeclaredField(key);
                    member.setAccessible(true);
                    return Optional.of(member);
                } catch (NoSuchFieldException missing) {
                    // Try inherited fields.
                } catch (RuntimeException inaccessible) {
                    break;
                }
            }
            return Optional.empty();
        });
        try {
            return field.isPresent() ? field.get().get(receiver) : null;
        } catch (IllegalAccessException inaccessible) {
            return null;
        }
    }

    static Object call(Object receiver, String name) {
        return invoke(receiver, name, null, null);
    }

    static Object invoke(Object receiver, String name, String parameterType, Object argument) {
        if (receiver == null) return null;
        Class<?> type = receiver.getClass();
        String signature = parameterType == null ? name : name + ":" + parameterType;
        Optional<Method> method = BY_TYPE.get(type).methods.computeIfAbsent(signature, key -> {
            try {
                Method member = parameterType == null ? type.getMethod(name)
                        : type.getMethod(name, Class.forName(parameterType, false, type.getClassLoader()));
                if (!java.lang.reflect.Modifier.isPublic(member.getDeclaringClass().getModifiers())) {
                    member.setAccessible(true);
                }
                return Optional.of(member);
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                return Optional.empty();
            }
        });
        try {
            if (!method.isPresent()) return null;
            return parameterType == null ? method.get().invoke(receiver) : method.get().invoke(receiver, argument);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return null;
        }
    }
}
