package demo;

import java.io.FileNotFoundException;
import java.io.InputStream;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.Test;

// Compiled into the synthetic app, never on the parent loader's classpath.
// Keep one API per witness so an unrelated taint cannot conceal a missed probe.
public class LookupTest {
    public String name;
    public String entry;
    public Path jar;
    public Object result;
    private final ClassLoader loader = getClass().getClassLoader();

    @Test public void forName() {
        try {
            result = Class.forName(name).getDeclaredFields().length;
        } catch (ClassNotFoundException e) {
            result = e.getClass().getName();
        }
    }

    @Test public void loadClass() {
        try {
            result = loader.loadClass(name).getDeclaredFields().length;
        } catch (ClassNotFoundException e) {
            result = e.getClass().getName();
        }
    }

    @Test public void resources() {
        try (var matches = loader.resources(entry)) {
            result = matches.count();
        }
    }

    @Test public void findResource() {
        var url = ((URLClassLoader) loader).findResource(entry);
        result = String.valueOf(url);
    }

    @Test public void zipStream() throws Exception {
        try (var zip = new ZipFile(jar.toFile());
             var in = zip.getInputStream(new ZipEntry(entry))) {
            result = in == null ? "absent" : contents(in);
        }
    }

    @Test public void size() throws Exception {
        result = Files.size(jar);
    }

    @Test public void invoke() throws Exception {
        var load = ClassLoader.class.getMethod("loadClass", String.class);
        try {
            result = ((Class<?>) load.invoke(loader, name)).getDeclaredFields().length;
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof ClassNotFoundException)) throw e;
            result = e.getCause().getClass().getName();
        }
    }

    @Test public void jarUrl() throws Exception {
        var connection = URI.create("jar:" + jar.toUri() + "!/" + entry).toURL().openConnection();
        connection.setUseCaches(false);
        try (var in = connection.getInputStream()) {
            result = contents(in);
        } catch (FileNotFoundException e) {
            result = e.getClass().getName();
        }
    }

    private String contents(InputStream in) throws Exception {
        return Base64.getEncoder().encodeToString(in.readAllBytes());
    }

    @Test public void descriptor() {
        try {
            result = MethodType.fromMethodDescriptorString("()L" + name.replace('.', '/') + ";", loader)
                    .returnType().getDeclaredFields().length;
        } catch (TypeNotPresentException e) {
            result = e.getClass().getName();
        }
    }

    @Test public void pure() {
        result = 42;
    }
}
