package dev.axiom.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** Reuse the isolated compiler (including its IntelliJ caches) for the test worker's lifetime. */
final class KotlinTestCompiler {
    private static final URLClassLoader LOADER = compilerLoader();

    private static URLClassLoader compilerLoader() {
        try {
            assertNull(KotlinTestCompiler.class.getClassLoader().getResource(
                    "org/jetbrains/kotlin/cli/jvm/K2JVMCompiler.class"), "Compiler leaked onto test runtime classpath");
            String classpath = System.getProperty("axiom.test.kotlinCompiler");
            if (classpath == null) throw new IllegalStateException("Run via Gradle to resolve the fixture compiler");
            String[] files = classpath.split(File.pathSeparator);
            URL[] urls = new URL[files.length];
            for (int i = 0; i < files.length; i++) urls[i] = Path.of(files[i]).toUri().toURL();
            var loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
            assertEquals("2.2.0", loader.loadClass("org.jetbrains.kotlin.config.KotlinCompilerVersion")
                    .getField("VERSION").get(null));
            return loader;
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static void compile(Path source, Path output) throws Exception {
        Class<?> compiler = LOADER.loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler");
        var stdlib = LOADER.loadClass("kotlin.Unit").getProtectionDomain().getCodeSource().getLocation();
        // Exercise class-based lambdas explicitly (Kotlin 2.2 defaults to invokedynamic).
        String[] args = {"-no-stdlib", "-no-reflect", "-classpath", Path.of(stdlib.toURI()).toString(),
                "-Xlambdas=class", "-d", output.toString(), source.toString()};
        var diagnostics = new ByteArrayOutputStream();
        try (var stream = new PrintStream(diagnostics, true, StandardCharsets.UTF_8)) {
            Object status = compiler.getMethod("exec", PrintStream.class, String[].class)
                    .invoke(compiler.getConstructor().newInstance(), stream, args);
            assertEquals("OK", status.toString(), () -> diagnostics.toString(StandardCharsets.UTF_8));
        }
    }
}
