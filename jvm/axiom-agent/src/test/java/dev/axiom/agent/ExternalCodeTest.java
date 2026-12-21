package dev.axiom.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.Base64;
import java.util.List;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Code of downloaded artifacts gets no method probes in a class-isolated capture (its jars are part
 * of {@code TASK:}), but whatever it looks up by name is still recorded, and nothing that may be
 * the repository's own code is ever taken for it.
 */
class ExternalCodeTest {

    /** Stands in for a library class that calls nothing a witness needs. */
    public static class PlainLibrary {
        static int counter;

        public int twice(int x) {
            counter++;
            return x * 2;
        }
    }

    /** Stands in for a library class that reaches the repository by name. */
    public static class ReflectiveLibrary {
        static int counter;

        public Class<?> load(String name, ClassLoader loader) throws Exception {
            counter++;
            return Class.forName(name, false, loader);
        }

        public String env() {
            return System.getenv("AXIOM_NO_SUCH_VARIABLE");
        }
    }

    private static ExternalCode code(String... roots) {
        return ExternalCode.of(Base64.getUrlEncoder().withoutPadding()
                .encodeToString(String.join("\n", roots).getBytes(StandardCharsets.UTF_8)));
    }

    private static ProtectionDomain from(String jarUrl) throws Exception {
        return new ProtectionDomain(new CodeSource(new URL(jarUrl), (java.security.cert.Certificate[]) null), null);
    }

    private static byte[] bytesOf(Class<?> c) throws Exception {
        try (InputStream in = c.getResourceAsStream("/" + c.getName().replace('.', '/') + ".class")) {
            return in.readAllBytes();
        }
    }

    /** The class as the transformer leaves it, renamed out of the packages the agent never instruments. */
    private static byte[] library(Class<?> c, String name) throws Exception {
        org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
        String old = c.getName().replace('.', '/');
        new org.objectweb.asm.ClassReader(bytesOf(c)).accept(new org.objectweb.asm.commons.ClassRemapper(cw,
                new org.objectweb.asm.commons.SimpleRemapper(old, name)), 0);
        return cw.toByteArray();
    }

    private static final class Loader extends ClassLoader {
        Loader() {
            super(ExternalCodeTest.class.getClassLoader());
        }

        Object create(String name, byte[] bytes) throws Exception {
            return defineClass(name.replace('/', '.'), bytes, 0, bytes.length).getDeclaredConstructor().newInstance();
        }
    }

    @Test
    void onlyJarsOfTheGivenCachesAreExternal() {
        ExternalCode code = code("/home/u/.gradle/caches", "/home/u/.m2/repository");
        assertEquals(ExternalCode.Origin.LIBRARY,
                code.originOf("file:/home/u/.gradle/caches/modules-2/files-2.1/a/b/1/x/b-1.jar"));
        assertEquals(ExternalCode.Origin.ANDROID_FRAMEWORK, code.originOf(
                "jar:file:/home/u/.m2/repository/org/robolectric/android-all-instrumented/16/a.jar!/android/os/Build.class"));
        for (String own : List.of(
                "file:/work/app/build/intermediates/runtime_library_classes_jar/debug/classes.jar",
                "file:/work/app/build/tmp/kotlin-classes/debugUnitTest/",
                "file:/work/app/libs/vendor.jar",
                "file:/home/u/.gradle/caches/classes/",
                "file:/home/u/.gradle/caches/../../work/a.jar",
                "file:/home/u/.gradle/caches-of-mine/a.jar",
                "jrt:/java.base")) {
            assertEquals(ExternalCode.Origin.UNKNOWN, code.originOf(own), own);
        }
    }

    @Test
    void withoutUsableRootsNothingIsExternal() {
        assertNull(ExternalCode.of(null));
        assertNull(ExternalCode.of("not base64 !"));
        assertNull(code("relative/dir"));
        assertNull(code("/work/app/build/gradle-home/caches"), "could be taken for build outputs");
    }

    @Test
    void aLibraryClassWithoutLookupsIsLeftAloneAndTheSameClassOfTheRepositoryIsNot() throws Exception {
        AxiomClassTransformer transformer =
                new AxiomClassTransformer(List.of(), false, null, code("/home/u/.gradle/caches"));
        byte[] plain = library(PlainLibrary.class, "ext/one/PlainLibrary");
        assertNull(transformer.transform(new Loader(), "ext/one/PlainLibrary", null,
                from("file:/home/u/.gradle/caches/modules-2/files-2.1/a/a.jar"), plain));
        byte[] own = transformer.transform(new Loader(), "ext/one/PlainLibrary", null, from("file:/work/a.jar"), plain);
        assertTrue(new String(own, StandardCharsets.ISO_8859_1).contains("AxiomProbes"));
        // No code source: nobody knows where it comes from
        assertTrue(transformer.transform(new Loader(), "ext/one/PlainLibrary", null, null, plain) != null);
    }

    @Test
    void aLibraryClassKeepsItsLookupProbesOnly(@TempDir Path temp) throws Exception {
        AxiomClassTransformer transformer =
                new AxiomClassTransformer(List.of(), false, null, code("/home/u/.gradle/caches"));
        byte[] instrumented = transformer.transform(new Loader(), "ext/two/ReflectiveLibrary", null,
                from("file:/home/u/.gradle/caches/modules-2/files-2.1/a/a.jar"),
                library(ReflectiveLibrary.class, "ext/two/ReflectiveLibrary"));
        Object lib = new Loader().create("ext/two/ReflectiveLibrary", instrumented);

        Path out = temp.resolve("w.jsonl");
        AxiomProbes.configureOutput(out);
        AxiomProbes.beginTest("demo.LibTest#loads");
        Object loaded = lib.getClass().getMethod("load", String.class, ClassLoader.class)
                .invoke(lib, "java.util.ArrayList", ExternalCodeTest.class.getClassLoader());
        AxiomProbes.endTest("demo.LibTest#loads", true, 5L);
        AxiomProbes.beginTest("demo.LibTest#env");
        lib.getClass().getMethod("env").invoke(lib);
        AxiomProbes.endTest("demo.LibTest#env", true, 5L);

        assertEquals(java.util.ArrayList.class, loaded, "the arguments of Class.forName are unchanged");
        List<String> lines = Files.readAllLines(out);
        assertTrue(lines.get(0).contains("CLASS|java.util.ArrayList|"), lines.get(0));
        assertTrue(lines.get(0).contains("\"taints\":[]"), lines.get(0));
        // The lookup names its call site; only an atom would make the method itself a dependency
        assertFalse(lines.get(0).contains("M:ext/two"), lines.get(0));
        assertFalse(lines.get(0).contains("H:ext/two"), lines.get(0));
        // Only the Android framework may read the environment unnoticed
        assertTrue(lines.get(1).contains("ENV_VAR_LOOKUP:ext/two/ReflectiveLibrary#env"), lines.get(1));
    }

    @Test
    void theAndroidFrameworkMayReadTheEnvironment() throws Exception {
        AxiomClassTransformer transformer =
                new AxiomClassTransformer(List.of(), false, null, code("/home/u/.m2/repository"));
        byte[] instrumented = transformer.transform(new Loader(), "ext/three/ReflectiveLibrary", null,
                from("file:/home/u/.m2/repository/org/robolectric/android-all-instrumented/16/a.jar"),
                library(ReflectiveLibrary.class, "ext/three/ReflectiveLibrary"));
        String text = new String(instrumented, StandardCharsets.ISO_8859_1);
        assertFalse(text.contains("ENV_VAR_LOOKUP"));
        assertTrue(text.contains("recordClassLookup"));
    }

    // ---- snapshot without a manifest ---------------------------------------------------------

    @Test
    void aSnapshotWithoutAManifestDoesNotTrustJarsThatHoldRepositoryClasses(@TempDir Path temp) throws Exception {
        Path repo = temp.resolve("repo");
        Path classes = Files.createDirectories(repo.resolve("app/build/classes/java/main/demo"));
        Files.write(classes.resolve("Own.class"), library(PlainLibrary.class, "demo/Own"));
        Path library = jar(temp.resolve("lib.jar"), "other/Lib.class");
        Path ownInCache = jar(temp.resolve("transformed-app.jar"), "demo/Own.class");

        assertEquals("1", sealed(repo, temp.resolve("a"), library.toString()));
        assertEquals("0", sealed(repo, temp.resolve("b"), library + "\n" + ownInCache));
        assertEquals("0", sealed(repo, temp.resolve("c"), temp.resolve("gone.jar").toString()));
        assertEquals("0", sealed(repo, temp.resolve("d"), null), "a witness without its list of jars");
    }

    private static Path jar(Path file, String entry) throws Exception {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new ZipEntry(entry));
            out.write(1);
        }
        return file;
    }

    private static String sealed(Path repo, Path dir, String jars) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("w.jsonl"), "{\"test\":\"demo.T#t\",\"passed\":true,\"rec_v\":2,\"ext\":true,"
                + "\"duration_us\":5,\"sealed\":true,\"taints\":[],\"lookups\":[],\"atoms\":[\"H:demo/Own\"]}\n");
        if (jars != null) Files.writeString(dir.resolve("w.jsonl" + AxiomProbes.EXTERNAL_JARS_SUFFIX), jars + "\n");
        Path golden = dir.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, dir, golden, null);
        for (String line : Files.readAllLines(golden)) {
            String[] cols = line.split("\t");
            if (cols[0].equals("T") && cols[1].equals("demo.T#t")) return cols[3];
        }
        return "missing";
    }
}
