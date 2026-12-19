package dev.axiom.apksim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.agent.AxiomClassTransformer;
import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Witnesses of tests that run inside a packaged app: what it carries beside its code must select them. */
class PackagedAppWitnessTest {

    private static final String RES = "demo/generated/resources/Res";

    @TempDir
    Path temp;
    private Path repo;
    private Path witnesses;

    @BeforeEach
    void setUp() throws Exception {
        repo = Files.createDirectories(temp.resolve("repo"));
        witnesses = Files.createDirectories(temp.resolve("w"));
        AxiomProbes.reset();
        AxiomProbes.setCumulative(false);
        AxiomProbes.configureOutput(witnesses.resolve("w.jsonl"));
    }

    @AfterEach
    void tearDown() {
        AxiomProbes.reset();
    }

    private void file(String path, String text) throws Exception {
        Path f = repo.resolve(path);
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
    }

    private AxiomMain.SelectionResult selectAfter(String path, String text) throws Exception {
        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnesses, golden, null);
        file(path, text);
        return AxiomMain.computeSelection(repo, golden, null);
    }

    @Test
    void aPictureSelectsTheTestsThatReadItsKeyInAnyVariant() throws Exception {
        file("ui/src/commonMain/composeResources/drawable/logo.xml", "<vector/>");
        file("ui/src/commonMain/composeResources/drawable/other-one.webp", "x");
        AxiomProbes.beginTest("demo.ATest#logo");
        AxiomProbes.recordResourceKey("R:compose:logo");
        AxiomProbes.endTest("demo.ATest#logo", true, 1);
        AxiomProbes.beginTest("demo.ATest#other");
        AxiomProbes.recordResourceKey("R:compose:other_one");
        AxiomProbes.endTest("demo.ATest#other", true, 1);
        assertEquals(Set.of("demo.ATest#logo"),
                selectAfter("ui/src/commonMain/composeResources/drawable-dark/logo.xml", "<vector dark='1'/>").toRun());
        file("ui/src/commonMain/composeResources/drawable/other-one.webp", "y");
        assertEquals(Set.of("demo.ATest#logo", "demo.ATest#other"),
                AxiomMain.computeSelection(repo, temp.resolve("golden.axg"), null).toRun());
    }

    @Test
    void aStringAndAPictureOfTheSameNameBothCount() throws Exception {
        file("ui/src/commonMain/composeResources/drawable/logo.xml", "<vector/>");
        file("ui/src/commonMain/composeResources/values/strings.xml", "<resources><string name=\"logo\">A</string></resources>");
        AxiomProbes.beginTest("demo.ATest#logo");
        AxiomProbes.recordResourceKey("R:compose:logo");
        AxiomProbes.endTest("demo.ATest#logo", true, 1);
        assertEquals(1, selectAfter("ui/src/commonMain/composeResources/drawable/logo.xml", "<vector b='1'/>").toRun().size());
        assertEquals(1, selectAfter("ui/src/commonMain/composeResources/values/strings.xml",
                "<resources><string name=\"logo\">B</string></resources>").toRun().size());
    }

    /** {@code Res.readBytes(path)} as Compose generates it, called by a class that keeps what it read. */
    @Test
    void aFileReadOnceIsADependencyOfEveryLaterTestOfTheClassThatKeepsIt() throws Exception {
        file("ui/src/commonMain/composeResources/files/figure.json", "{}");
        file("ui/src/commonMain/composeResources/files/unused.json", "{}");
        AxiomClassTransformer t = new AxiomClassTransformer(List.of("demo/"), false, "android");
        Map<String, byte[]> classes = Map.of(
                "demo.generated.resources.Res", t.transform(null, RES, null, null, resClass()),
                "demo.Sheets", t.transform(null, "demo/Sheets", null, null, sheets("demo/Sheets")),
                "demo.Unrelated", t.transform(null, "demo/Unrelated", null, null, sheets("demo/Unrelated")));
        ClassLoader app = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] b = classes.get(name);
                if (b == null) throw new ClassNotFoundException(name);
                return defineClass(name, b, 0, b.length);
            }
        };
        run("demo.BTest#reads", app.loadClass("demo.Sheets"), "load");
        run("demo.BTest#usesWhatWasKept", app.loadClass("demo.Sheets"), "cached");
        run("demo.BTest#unrelated", app.loadClass("demo.Unrelated"), "cached");

        List<String> lines = Files.readAllLines(witnesses.resolve("w.jsonl"));
        assertTrue(lines.get(0).contains("\"R:compose-file:files/figure.json\""), lines.get(0));
        assertTrue(lines.get(1).contains("\"R:compose-file:files/figure.json\""), lines.get(1));
        assertFalse(lines.get(2).contains("compose-file"), lines.get(2));
        assertTrue(lines.stream().allMatch(l -> l.contains("\"ENV:android\"") && !l.contains("ENV:robolectric")));

        assertEquals(Set.of("demo.BTest#reads", "demo.BTest#usesWhatWasKept"),
                selectAfter("ui/src/commonMain/composeResources/files/figure.json", "{\"a\":1}").toRun());
        assertEquals(Set.of(), selectAfter("ui/src/commonMain/composeResources/files/unused.json", "[]").toRun());
    }

    private static void run(String id, Class<?> cls, String method) throws Exception {
        AxiomProbes.beginTest(id);
        cls.getMethod(method).invoke(null);
        AxiomProbes.endTest(id, true, 1);
    }

    @Test
    void manifestsResourcesAndAssetsSelectEveryTestOfAPackagedApp() throws Exception {
        file("app/src/main/AndroidManifest.xml", "<manifest/>");
        for (String changed : List.of("app/src/main/AndroidManifest.xml", "app/src/main/res/drawable/icon.xml",
                "app/src/main/res/xml/paths.xml", "app/src/main/assets/a.txt",
                "lib/src/main/resources/META-INF/services/demo.Service")) {
            AxiomProbes.reset();
            AxiomProbes.beginTest("demo.CTest#any");
            AxiomProbes.recordResourceKey("ENV:android");
            AxiomProbes.endTest("demo.CTest#any", true, 1);
            assertEquals(Set.of("demo.CTest#any"), selectAfter(changed, "<changed/>").toRun(), changed);
        }
    }

    @Test
    void aResourceServedFromTheAppIsTrackedByASourceFileWithTheSameContent() throws Exception {
        file("fake/src/main/resources/fake/clip.mp4", "video");
        ClassLoader app = packagedApp(Map.of("fake/clip.mp4", "video", "fake/generated.txt", "made by the build"));
        AxiomProbes.beginTest("demo.DTest#plays");
        AxiomProbes.recordResourceLookup(app, "fake/clip.mp4", false, "demo/Fake#<clinit>");
        AxiomProbes.endTest("demo.DTest#plays", true, 1);
        AxiomProbes.beginTest("demo.DTest#generated");
        AxiomProbes.recordResourceLookup(app, "fake/generated.txt", false, "demo/Fake#read");
        AxiomProbes.endTest("demo.DTest#generated", true, 1);

        AxiomMain.SelectionResult unrelated = selectAfter("README.md", "x");
        assertEquals(Set.of("demo.DTest#generated"), unrelated.toRun(), "no source to watch: always runs");
        assertEquals(Set.of("demo.DTest#generated", "demo.DTest#plays"),
                selectAfter("fake/src/main/resources/fake/clip.mp4", "another").toRun());
    }

    /** A loader that serves resources as apksim does, from {@code apksim:/app/<name>}. */
    private static ClassLoader packagedApp(Map<String, String> content) throws Exception {
        URLStreamHandler handler = new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL u) {
                return new URLConnection(u) {
                    @Override
                    public void connect() {}

                    @Override
                    public java.io.InputStream getInputStream() throws java.io.IOException {
                        String text = content.get(u.getPath().substring("/app/".length()));
                        if (text == null) throw new java.io.FileNotFoundException(u.toString());
                        return new java.io.ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
                    }
                };
            }
        };
        return new java.net.URLClassLoader(new URL[] {new URL(null, "apksim:/app/", handler)}, null);
    }

    private static byte[] resClass() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, RES, null, "java/lang/Object", null);
        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "readBytes",
                "(Ljava/lang/String;)Ljava/lang/Object;", null, null);
        m.visitCode();
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitInsn(Opcodes.ARETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] sheets(String name) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "load", "()V", null, null);
        m.visitCode();
        m.visitLdcInsn("files/figure.json");
        m.visitMethodInsn(Opcodes.INVOKESTATIC, RES, "readBytes", "(Ljava/lang/String;)Ljava/lang/Object;", false);
        m.visitInsn(Opcodes.POP);
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "cached", "()V", null, null);
        m.visitCode();
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
