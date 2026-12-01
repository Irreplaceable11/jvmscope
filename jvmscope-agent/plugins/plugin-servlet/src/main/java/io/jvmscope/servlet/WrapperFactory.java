package io.jvmscope.servlet;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;

/** Wrapper classes link to the container's own Servlet API without defining classes in its loader. */
final class WrapperFactory extends ClassLoader {
    private static final String PACKAGE = "io.jvmscope.servlet.bridge.";
    WrapperFactory(ClassLoader container) { super(container); }

    @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (!name.startsWith(PACKAGE)) return super.loadClass(name, resolve);
        synchronized (getClassLoadingLock(name)) {
            Class<?> result = findLoadedClass(name);
            if (result == null) result = findClass(name);
            if (resolve) resolveClass(result);
            return result;
        }
    }

    @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
        if (!name.startsWith(PACKAGE)) throw new ClassNotFoundException(name);
        String resource = name.replace('.', '/') + ".class";
        try (InputStream source = WrapperFactory.class.getClassLoader().getResourceAsStream(resource)) {
            if (source == null) throw new ClassNotFoundException(name);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int count;
            while ((count = source.read(chunk)) >= 0) bytes.write(chunk, 0, count);
            byte[] data = bytes.toByteArray();
            return defineClass(name, data, 0, data.length);
        } catch (IOException ex) {
            throw new ClassNotFoundException(name, ex);
        }
    }

    static Constructor<?> constructor(Class<?> api, String namespace) throws ReflectiveOperationException {
        String name = PACKAGE + ("javax".equals(namespace) ? "JavaxRequest" : "JakartaRequest");
        return new WrapperFactory(api.getClassLoader()).loadClass(name).getConstructor(api, int.class, boolean.class);
    }
}
