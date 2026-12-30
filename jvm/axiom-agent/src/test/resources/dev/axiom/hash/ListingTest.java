package demo;

import java.io.File;
import java.lang.module.ModuleFinder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.jar.JarInputStream;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import org.junit.Test;
import org.junit.platform.commons.support.ReflectionSupport;

// Each test but the last two sees which classes there are without naming the new one. One API per test, as in LookupTest.
public class ListingTest {
    public Path jar;
    public Path module;
    public Object result;

    @Test public void walkModule() throws Exception {
        try (var files = Files.walk(module)) {
            result = files.filter(f -> f.toString().endsWith(".class")).count();
        }
    }

    @Test public void walkRepository() throws Exception {
        try (var files = Files.walk(module.getParent(), 20)) {
            result = files.filter(f -> f.toString().endsWith(".class")).count();
        }
    }

    @Test public void listRecursively() {
        result = classes(module.toFile());
    }

    private static int classes(File dir) {
        int count = 0;
        for (File file : dir.listFiles()) count += file.isDirectory() ? classes(file) : file.getName().endsWith(".class") ? 1 : 0;
        return count;
    }

    @Test public void moduleReader() throws Exception {
        var found = ModuleFinder.of(jar).findAll().iterator().next();
        try (var reader = found.open(); var names = reader.list()) {
            result = names.count();
        }
    }

    @Test public void kotlinReadBytes() throws Exception {
        result = kotlin.io.TextStreamsKt.readBytes(jar.toUri().toURL()).length;
    }

    @Test public void jarStream() throws Exception {
        int count = 0;
        try (var in = new JarInputStream(jar.toUri().toURL().openStream())) {
            while (in.getNextEntry() != null) count++;
        }
        result = count;
    }

    @Test public void junitScan() {
        var before = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(getClass().getClassLoader());
        try {
            var root = module.resolve("build/classes/kotlin/debug").toUri();
            result = ReflectionSupport.findAllClassesInClasspathRoot(root, c -> true, n -> true).size();
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    @Test public void junitPackageScan() {
        var before = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(getClass().getClassLoader());
        try {
            result = ReflectionSupport.findAllClassesInPackage("demo", c -> true, n -> true).size();
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    @Test public void junitInvoke() throws Exception {
        result = ReflectionSupport.invokeMethod(Files.class.getMethod("size", Path.class), null, jar);
    }

    @Test public void expression() throws Exception {
        result = new java.beans.Expression(jar.toFile(), "length", new Object[0]).getValue();
    }

    @Test public void compilerFileManager() throws Exception {
        int count = 0;
        try (var files = ToolProvider.getSystemJavaCompiler().getStandardFileManager(null, null, null)) {
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, List.of(jar));
            for (var file : files.list(StandardLocation.CLASS_PATH, "demo", EnumSet.of(JavaFileObject.Kind.CLASS), true)) count++;
        }
        result = count;
    }

    @Test public void walkSources() throws Exception {
        try (var files = Files.walk(module.resolve("src"))) {
            result = files.count();
        }
    }

    @Test public void pure() {
        result = 42;
    }
}
