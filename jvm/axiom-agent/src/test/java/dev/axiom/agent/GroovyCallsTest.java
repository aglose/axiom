package dev.axiom.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.boot.AxiomProbes;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the Groovy compiler makes of a call, written in Java. scripts/test-engine-fallback.sh runs real Groovy. */
class GroovyCallsTest {
    @TempDir Path tmp;

    @AfterEach void clear() {
        AxiomProbes.reset();
    }

    @Test void callsThatNoProbeCanFollowLaterAreATaint() throws Exception {
        Path classes = compile(Map.of(
                "groovy.lang.GroovyObject", "package groovy.lang; public interface GroovyObject {}",
                "io.github.classgraph.ClassGraph", "package io.github.classgraph; public class ClassGraph {}",
                "org.codehaus.groovy.runtime.ScriptBytecodeAdapter", """
                        package org.codehaus.groovy.runtime;
                        public class ScriptBytecodeAdapter {
                            public static Object getMethodPointer(Object of, String name) { return null; }
                            public static Object invokeNewN(Class<?> sender, Object type, String name, Object[] arguments) { return null; }
                        }
                        """,
                "fixture.RateSpec", """
                        package fixture;
                        import org.codehaus.groovy.runtime.ScriptBytecodeAdapter;
                        public class RateSpec implements groovy.lang.GroovyObject {
                            public static void read() { ScriptBytecodeAdapter.getMethodPointer(java.nio.file.Files.class, "readString"); }
                            public static void exists() { ScriptBytecodeAdapter.getMethodPointer(java.io.File.class, "exists"); }
                            public static void trim() { ScriptBytecodeAdapter.getMethodPointer(String.class, "trim"); }
                            public static void scan() {
                                ScriptBytecodeAdapter.invokeNewN(RateSpec.class, io.github.classgraph.ClassGraph.class, "<init>", new Object[0]);
                            }
                        }
                        """));
        var transformer = new AxiomClassTransformer(List.of(), false);
        // Groovy may be on the class path of this test: only the probes come from there
        var probes = new ClassLoader(ClassLoader.getPlatformClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (name.startsWith("dev.axiom.")) return GroovyCallsTest.class.getClassLoader().loadClass(name);
                throw new ClassNotFoundException(name);
            }
        };
        try (var loader = new URLClassLoader(new URL[] {classes.toUri().toURL()}, probes) {
            Class<?> spec() throws Exception {
                byte[] probed = transformer.transform(this, "fixture/RateSpec", null, null,
                        Files.readAllBytes(classes.resolve("fixture/RateSpec.class")));
                return defineClass("fixture.RateSpec", probed, 0, probed.length);
            }
        }) {
            Class<?> spec = loader.spec();
            assertTrue(witness(spec, "read").contains("FILESYSTEM_READ:fixture/RateSpec#read"));
            assertTrue(witness(spec, "exists").contains("FILESYSTEM_READ:fixture/RateSpec#exists"));
            assertTrue(witness(spec, "scan").contains("ARCHIVE_ENUMERATION:fixture/RateSpec#scan"));
            assertFalse(witness(spec, "trim").contains("FILESYSTEM_READ"));
        }
    }

    @Test void theClassesOfExtensionModulesAreRecordedWhenGroovyLoadsThem() {
        assertFalse(AxiomClassTransformer.isNeverRecorded("H:org/codehaus/groovy/runtime/m12n/SimpleExtensionModule"));
        assertTrue(AxiomClassTransformer.isNeverRecorded("H:org/codehaus/groovy/runtime/m12n/ExtensionModuleScanner"));
    }

    private String witness(Class<?> spec, String test) throws Exception {
        Path file = tmp.resolve(test + ".jsonl");
        AxiomProbes.reset();
        AxiomProbes.configureOutput(file);
        AxiomProbes.beginTest("fixture.RateSpec#" + test);
        spec.getMethod(test).invoke(null);
        AxiomProbes.endTest("fixture.RateSpec#" + test, true, 1);
        return Files.readString(file);
    }

    private Path compile(Map<String, String> sources) throws Exception {
        List<String> arguments = new ArrayList<>(List.of("-d", Files.createDirectories(tmp.resolve("classes")).toString()));
        for (var e : sources.entrySet()) {
            Path file = tmp.resolve("src/" + e.getKey().replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            arguments.add(Files.writeString(file, e.getValue()).toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, arguments.toArray(new String[0])));
        return tmp.resolve("classes");
    }
}
