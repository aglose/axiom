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

        public Object proxy() {
            return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{Runnable.class}, (proxy, method, args) -> method.getDeclaredAnnotations());
        }

        public boolean hasCache() {
            return new java.io.File("/data/cache").exists();
        }

        public String env() {
            return System.getenv("AXIOM_NO_SUCH_VARIABLE");
        }
    }

    /** Stand in for a type of the repository and a downloaded plugin compiled against it. */
    public interface OwnType {
        default String greet() {
            return "a";
        }
    }

    public static class Vendor implements OwnType {}

    /** Stand in for a library type with the shape of an archive, and a library class that lists one through it. */
    public interface ZipView {
        java.util.Enumeration<?> entries();
    }

    public static class Lister {
        public Object list(ZipView view) {
            return view.entries();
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
        return renamed(c, java.util.Map.of(c.getName().replace('.', '/'), name));
    }

    private static byte[] renamed(Class<?> c, java.util.Map<String, String> names) throws Exception {
        org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
        new org.objectweb.asm.ClassReader(bytesOf(c)).accept(new org.objectweb.asm.commons.ClassRemapper(cw,
                new org.objectweb.asm.commons.SimpleRemapper(names)), 0);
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

        AxiomProbes.beginTest("demo.LibTest#proxy");
        lib.getClass().getMethod("proxy").invoke(lib);
        AxiomProbes.endTest("demo.LibTest#proxy", true, 5L);
        assertTrue(Files.readAllLines(out).get(2).contains("\"taints\":[]"), "a proxy of a JDK interface needs nothing");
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
        assertFalse(text.contains("recordProxy") || text.contains("recordFile"));
    }

    @Test
    void aRepositoryTypeThatALibraryClassExtendsIsRecordedWhicheverLoadsFirst(@TempDir Path temp) throws Exception {
        for (boolean libraryFirst : new boolean[] {true, false}) {
            String pkg = libraryFirst ? "ext/four/" : "ext/five/";
            var names = java.util.Map.of(OwnType.class.getName().replace('.', '/'), pkg + "OwnType",
                    Vendor.class.getName().replace('.', '/'), pkg + "Vendor");
            byte[] own = renamed(OwnType.class, names);
            byte[] vendor = renamed(Vendor.class, names);
            AxiomClassTransformer transformer =
                    new AxiomClassTransformer(List.of(), false, null, code("/home/u/.gradle/caches"));
            ProtectionDomain jar = from("file:/home/u/.gradle/caches/modules-2/files-2.1/a/a.jar");

            AxiomProbes.reset();
            Path out = temp.resolve(libraryFirst + ".jsonl");
            AxiomProbes.configureOutput(out);
            AxiomProbes.beginTest("demo.LibTest#plugin");
            if (libraryFirst) transformer.transform(new Loader(), pkg + "Vendor", null, jar, vendor);
            transformer.transform(new Loader(), pkg + "OwnType", null, from("file:/work/a.jar"), own);
            if (!libraryFirst) transformer.transform(new Loader(), pkg + "Vendor", null, jar, vendor);
            AxiomProbes.endTest("demo.LibTest#plugin", true, 5L);

            String line = Files.readString(out);
            assertTrue(line.contains("\"H:" + pkg + "OwnType\""), line);
            assertFalse(line.contains("H:" + pkg + "Vendor"), line);
        }
    }

    @Test
    void anArchiveListedThroughAnInterfaceOfALibraryKeepsItsProbe() throws Exception {
        AxiomClassTransformer transformer =
                new AxiomClassTransformer(List.of(), false, null, code("/home/u/.gradle/caches"));
        byte[] out = transformer.transform(new Loader(), "ext/six/Lister", null,
                from("file:/home/u/.gradle/caches/modules-2/files-2.1/a/a.jar"), library(Lister.class, "ext/six/Lister"));
        assertTrue(out != null && new String(out, StandardCharsets.ISO_8859_1).contains("taintIfArchive"));
    }

    @Test
    void aTestThatRanNoProbeIsNotSealedByWhatEarlierClassesLeft(@TempDir Path temp) throws Exception {
        AxiomProbes.reset();
        AxiomProbes.setCumulative(true);
        try {
            Path out = temp.resolve("w.jsonl");
            AxiomProbes.configureOutput(out);
            int atom = AxiomProbes.registerAtom("M:demo/A#a()V");
            AxiomProbes.beginTest("demo.ATest#a");
            AxiomProbes.hit(atom);
            AxiomProbes.endTest("demo.ATest#a", true, 5L);
            AxiomProbes.beginTest("demo.BTest#b");
            AxiomProbes.endTest("demo.BTest#b", true, 5L);
            AxiomProbes.beginTest("demo.CTest#c");
            AxiomProbes.hit(atom);
            AxiomProbes.endTest("demo.CTest#c", true, 5L);

            List<String> lines = Files.readAllLines(out);
            assertTrue(lines.get(0).contains("\"taints\":[]"), lines.get(0));
            assertTrue(lines.get(1).contains("\"taints\":[\"NOTHING_RECORDED\"]"), lines.get(1));
            assertTrue(lines.get(2).contains("\"taints\":[]"), lines.get(2));
        } finally {
            AxiomProbes.setCumulative(false);
            AxiomProbes.reset();
        }
    }

    // ---- snapshot -----------------------------------------------------------------------------

    @Test
    void aSnapshotSealsOnlyWithAManifestAndWithoutRepositoryClassesInCachedJars(@TempDir Path temp) throws Exception {
        Path repo = temp.resolve("repo");
        Path classes = Files.createDirectories(repo.resolve("app/build/classes/java/main/demo"));
        Files.write(classes.resolve("Own.class"), library(PlainLibrary.class, "demo/Own"));
        Path library = jar(temp.resolve("lib.jar"), "other/Lib.class");
        Path ownInCache = jar(temp.resolve("transformed-app.jar"), "demo/Own.class");
        Path manifest = temp.resolve("classpaths.tsv");
        Files.writeString(manifest, ":app\ttest\t" + repo.resolve("app") + "\t" + classes.getParent()
                + java.io.File.pathSeparator + library + "\t\t\n");

        assertEquals("1", sealed(repo, temp.resolve("a"), library.toString(), manifest));
        assertEquals("1", sealed(repo, temp.resolve("empty"), "", manifest), "nothing to list");
        assertEquals("0", sealed(repo, temp.resolve("b"), library + "\n" + ownInCache, manifest));
        assertEquals("0", sealed(repo, temp.resolve("c"), temp.resolve("gone.jar").toString(), manifest));
        assertEquals("0", sealed(repo, temp.resolve("d"), null, manifest), "a witness without its list of jars");
        assertEquals("0", sealed(repo, temp.resolve("e"), library.toString(), null), "nothing tracks the library jars");
    }

    private static Path jar(Path file, String entry) throws Exception {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new ZipEntry(entry));
            out.write(1);
        }
        return file;
    }

    private static String sealed(Path repo, Path dir, String jars, Path manifest) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("w.jsonl"), "{\"test\":\"demo.T#t\",\"task_dir\":\"" + repo.resolve("app")
                + "\",\"task_name\":\"test\",\"passed\":true,\"rec_v\":2,\"ext\":true,"
                + "\"duration_us\":5,\"sealed\":true,\"taints\":[],\"lookups\":[],\"atoms\":[\"H:demo/Own\"]}\n");
        if (jars != null) Files.writeString(dir.resolve("w.jsonl" + AxiomProbes.EXTERNAL_JARS_SUFFIX), jars + "\n");
        Path golden = dir.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, dir, golden, null, null, true, manifest);
        for (String line : Files.readAllLines(golden)) {
            String[] cols = line.split("\t");
            if (cols[0].equals("T") && cols[1].equals("demo.T#t")) return cols[3];
        }
        return "missing";
    }

    static class Readers {
        @org.junit.jupiter.params.provider.CsvFileSource(files = "rates.csv")
        void rates(int value) {}


        void read(java.io.File file) throws Exception {
            new ProcessBuilder("tool").start();
            System.load(file.getPath());
            javax.imageio.ImageIO.read(file);
            javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file);
        }
    }

    @Test
    void inputsOpenedOutsideTheRecorderTaintTheirCaller() throws Exception {
        byte[] bytes = library(Readers.class, "prices/Readers");
        assertTrue(AxiomClassTransformer.needsLookupProbes(new org.objectweb.asm.ClassReader(bytes), null,
                ExternalCode.Origin.LIBRARY));
        byte[] probed = new AxiomClassTransformer(List.of(), false)
                .transform(getClass().getClassLoader(), "prices/Readers", null, null, bytes);
        String code = new String(probed, StandardCharsets.ISO_8859_1);
        assertTrue(code.contains("OPAQUE_INPUT:CsvFileSource:prices/Readers#rates"));
        for (String call : List.of("java/lang/ProcessBuilder#start", "java/lang/System#load",
                "javax/imageio/ImageIO#read", "javax/xml/parsers/DocumentBuilder#parse")) {
            assertTrue(code.contains("OPAQUE_INPUT:" + call + ":prices/Readers#read"), call);
        }
    }

    /** The shape of {@code org.conscrypt.NativeLibraryUtil}. */
    public static class NativeLoader {
        public static void loadLibrary(String name, boolean absolute) {
            if (absolute) System.load(name);
            else System.loadLibrary(name);
        }
    }

    @Test
    void onlyTheLibraryThatConscryptUnpacksIsNoTaint() throws Exception {
        String conscrypt = "org/conscrypt/NativeLibraryUtil";
        String jar = "file:/home/u/.gradle/caches/modules-2/files-2.1/org.conscrypt/conscrypt-openjdk-uber/1/x/c-1.jar";
        String load = "OPAQUE_INPUT:java/lang/System#load:";
        String loadLibrary = "OPAQUE_INPUT:java/lang/System#loadLibrary:";
        String unpacked = loaderCode(conscrypt, from(jar));
        assertFalse(unpacked.contains(load), "the file comes from the jar");
        assertTrue(unpacked.contains(loadLibrary), "the file comes from java.library.path");
        String own = loaderCode(conscrypt, from("file:/repo/vendored/build/classes/java/main/"));
        assertTrue(own.contains(load) && own.contains(loadLibrary), "a copy in the repository");
        String other = loaderCode("prices/NativeLibraryUtil", from(jar));
        assertTrue(other.contains(load) && other.contains(loadLibrary), "another library");
    }

    private static String loaderCode(String name, ProtectionDomain domain) throws Exception {
        byte[] probed = new AxiomClassTransformer(List.of(), false, null, code("/home/u/.gradle/caches"))
                .transform(ExternalCodeTest.class.getClassLoader(), name, null, domain, library(NativeLoader.class, name));
        return new String(probed, StandardCharsets.ISO_8859_1);
    }

    /** Kotest scans with ClassGraph, whose own code has no probes. Any other caller depends on what a scan finds. */
    @Test
    void aCallToClassGraphIsATaint() throws Exception {
        var cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
        cw.visit(61, 1, "prices/Rates", null, "java/lang/Object", null);
        var mv = cw.visitMethod(9, "scan", "()V", null, null);
        mv.visitCode();
        mv.visitTypeInsn(187, "io/github/classgraph/ClassGraph");
        mv.visitInsn(89);
        mv.visitMethodInsn(183, "io/github/classgraph/ClassGraph", "<init>", "()V", false);
        mv.visitInsn(87);
        mv.visitInsn(177);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        byte[] caller = cw.toByteArray();
        assertTrue(AxiomClassTransformer.needsLookupProbes(new org.objectweb.asm.ClassReader(caller), null,
                ExternalCode.Origin.LIBRARY));
        var transformer = new AxiomClassTransformer(List.of(), false);
        byte[] probed = transformer.transform(getClass().getClassLoader(), "prices/Rates", null, null, caller);
        assertTrue(new String(probed, StandardCharsets.ISO_8859_1).contains("ARCHIVE_ENUMERATION:prices/Rates#scan"));
        assertNull(transformer.transform(getClass().getClassLoader(), "io/github/classgraph/Scanner", null, null, caller));
    }
}
