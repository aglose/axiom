package dev.axiom.agent;

import static org.junit.jupiter.api.Assertions.*;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/** Files, directories and proxies a test looks at, from the instrumented call to the selection. */
class CaptureBoundariesTest {
    /** Below java.io.tmpdir, as a checkout of some CI systems is. */
    @TempDir Path repo;
    @TempDir Path scratch;
    private final AxiomClassTransformer transformer = new AxiomClassTransformer(List.of(), false);

    @AfterEach void clear() {
        AxiomProbes.reset();
        AxiomProbes.configureTask(null, null);
    }

    private static final String READER = """
            package fixture;
            import java.io.*;
            import java.nio.channels.*;
            import java.nio.file.*;
            import java.nio.file.attribute.*;
            import java.util.*;
            import java.util.stream.*;
            public class Reader {
                /** Methods named after what they depend on: content, type, directory, tree, missing, nothing. */
                public static void content_scanner(File f) throws Exception { try (var s = new Scanner(f)) { s.next(); } }
                public static void content_scannerCharset(File f) throws Exception { try (var s = new Scanner(f.toPath(), "UTF-8")) { s.next(); } }
                public static void content_random(File f) throws Exception { try (var r = new RandomAccessFile(f, "r")) { r.read(); } }
                public static void content_randomWritable(File f) throws Exception { try (var r = new RandomAccessFile(f.getPath(), "rw")) { r.read(); } }
                public static void content_channel(File f) throws Exception { try (var c = FileChannel.open(f.toPath())) { c.size(); } }
                public static void content_channelSet(File f) throws Exception { try (var c = FileChannel.open(f.toPath(), Set.of(StandardOpenOption.READ))) { c.size(); } }
                public static void content_byteChannel(File f) throws Exception { try (var c = Files.newByteChannel(f.toPath(), StandardOpenOption.READ)) { c.size(); } }
                public static void content_asyncChannel(File f) throws Exception { try (var c = AsynchronousFileChannel.open(f.toPath(), Set.of(StandardOpenOption.READ), null)) { c.size(); } }
                public static void content_size(File f) throws Exception { Files.size(f.toPath()); }
                public static void content_length(File f) { f.length(); }
                public static void content_url(File f) throws Exception { f.toURI().toURL().openStream().close(); }
                public static void type_exists(File f) { f.exists(); }
                public static void type_isRegularFile(File f) { Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS); }
                public static void content_attributes(File f) throws Exception { Files.readAttributes(f.toPath(), BasicFileAttributes.class).size(); }
                public static void type_reference(File f) { if (!Stream.of(f).allMatch(File::isFile)) throw new AssertionError(); }
                public static void type_boundReference(File f) { BooleanSupplier check = f::exists; if (!check.getAsBoolean()) throw new AssertionError(); }
                interface BooleanSupplier { boolean getAsBoolean(); }
                public static void content_dots(File f) throws Exception { Files.readString(Path.of(f.getParent(), ".", "sub", "..", f.getName())); }
                public static void content_mismatch(File f) throws Exception { Files.mismatch(f.toPath(), f.toPath()); }
                public static void content_copied(File f) throws Exception {
                    Path to = Files.createTempFile("copy", null);
                    Files.copy(f.toPath(), to, StandardCopyOption.REPLACE_EXISTING);
                    Files.delete(to);
                }
                public static void content_kotlinCopy(File f) throws Exception {
                    File to = File.createTempFile("copy", null);
                    kotlin.io.FilesKt.copyTo(f, to, true, 8192);
                    to.delete();
                }
                public static void content_kotlinLines(File f) { kotlin.io.FilesKt.forEachLine(f, java.nio.charset.StandardCharsets.UTF_8, line -> null); }
                public static void missing_exists(File f) { new File(f.getParentFile(), "absent.txt").exists(); }
                public static void missing_notExists(File f) { Files.notExists(f.toPath().resolveSibling("absent.txt")); }
                public static void directory_list(File f) { f.getParentFile().list(); }
                public static void directory_listFilesFiltered(File f) { f.getParentFile().listFiles((d, n) -> n.endsWith(".txt")); }
                public static void directory_stream(File f) throws Exception { try (var s = Files.newDirectoryStream(f.toPath().getParent(), "*.txt")) { s.iterator(); } }
                public static void directory_reference(File f) throws Exception { Stream.of(f.getParentFile()).map(File::listFiles).count(); Files.list(f.toPath().getParent()).close(); }
                public static void directory_kotlin(File f) throws Exception { kotlin.io.path.PathsKt.listDirectoryEntries(f.toPath().getParent(), "*"); }
                public static void tree_walk(File f) throws Exception { try (var s = Files.walk(f.toPath().getParent())) { s.count(); } }
                public static void tree_walkDepth(File f) throws Exception { try (var s = Files.walk(f.toPath().getParent(), 5)) { s.count(); } }
                public static void tree_kotlin(File f) throws Exception { kotlin.io.FilesKt.walkTopDown(f.getParentFile()).iterator().next(); var all = kotlin.io.FilesKt.walkBottomUp(f.getParentFile()).iterator(); while (all.hasNext()) all.next(); }
                public static void tree_kotlinPath(File f) throws Exception { var all = kotlin.io.path.PathsKt.walk(f.toPath().getParent()).iterator(); while (all.hasNext()) all.next(); }
                public static void nothing_scratch(File f) throws Exception {
                    Path dir = Files.createTempDirectory("scratch");
                    Path file = Files.writeString(dir.resolve("a"), "x");
                    if (!Files.exists(file) || Files.readString(file).isEmpty() || dir.toFile().listFiles().length != 1) throw new AssertionError();
                    try (var r = new RandomAccessFile(file.toFile(), "rw")) { r.read(); }
                    try (var c = FileChannel.open(file, StandardOpenOption.READ)) { c.size(); }
                    Files.delete(file);
                    Files.delete(dir);
                }
                public static void nothing_machine(File f) throws Exception { new File("/usr/lib").exists(); Files.isDirectory(Path.of("/usr")); new File("/usr").listFiles(); }
                public static void nothing_output(File f) throws Exception {
                    File out = new File(f.getParentFile().getParentFile(), "build/reports");
                    if (!out.exists()) out.mkdirs();
                    try (var c = FileChannel.open(out.toPath().resolve("r.txt"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) { }
                }
                public static void nothing(File f) { }
            }
            """;

    private Class<?> load(String name) throws Exception {
        Path classes = repo.resolve("build/classes/java/main");
        return new ClassLoader(getClass().getClassLoader()) {
            @Override protected Class<?> loadClass(String type, boolean resolve) throws ClassNotFoundException {
                Class<?> loaded = findLoadedClass(type);
                if (loaded != null) return loaded;
                boolean kotlin = type.startsWith("kotlin.io.");
                if (!kotlin && !type.startsWith("fixture.")) return super.loadClass(type, resolve);
                String file = type.replace('.', '/');
                try (var in = kotlin ? getResourceAsStream(file + ".class") : Files.newInputStream(classes.resolve(file + ".class"))) {
                    byte[] raw = in.readAllBytes();
                    byte[] probed = transformer.transform(this, file, null, null, raw);
                    return defineClass(type, probed != null ? probed : raw, 0, (probed != null ? probed : raw).length);
                } catch (IOException e) { throw new ClassNotFoundException(type, e); }
            }
            @Override public java.net.URL getResource(String resource) {
                Path file = classes.resolve(resource);
                try {
                    return Files.exists(file) ? file.toUri().toURL() : super.getResource(resource);
                } catch (java.net.MalformedURLException e) { throw new IllegalStateException(e); }
            }
        }.loadClass(name);
    }

    private void compile(String name, String source) throws Exception {
        Path src = Files.createDirectories(repo.resolve("src/main/java/fixture")).resolve(name + ".java");
        Files.writeString(src, source);
        Path classes = Files.createDirectories(repo.resolve("build/classes/java/main"));
        String kotlin = Path.of(kotlin.io.FilesKt.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-cp", kotlin + File.pathSeparator + classes, "-d", classes.toString(), src.toString()));
    }

    private Set<String> selected(Path golden) throws Exception {
        Set<String> kinds = new TreeSet<>();
        var selection = AxiomMain.computeSelection(repo, golden, null);
        for (String id : selection.toRun()) kinds.add(id.substring(id.indexOf('#') + 1).split("_")[0]);
        for (String id : selection.toSkip()) {
            assertFalse(kinds.contains(id.substring(id.indexOf('#') + 1).split("_")[0]), id + " is skipped, others like it run");
        }
        return kinds;
    }

    @Test void everyLookAtAFileOrDirectorySelectsTheTestWhenItsAnswerCanChange() throws Exception {
        compile("Reader", READER);
        Class<?> reader = load("fixture.Reader");
        Path file = Files.createDirectories(repo.resolve("data/sub")).resolveSibling("value.txt");
        Files.writeString(file, "one");
        Files.writeString(repo.resolve("data/sub/deep.txt"), "x");
        AxiomProbes.configureTask(repo.toString(), "test");
        Path out = scratch.resolve("w.jsonl");
        AxiomProbes.configureOutput(out);
        List<String> ids = new ArrayList<>();
        for (var method : reader.getDeclaredMethods()) {
            if (!method.getName().matches("(content|type|missing|directory|tree|nothing).*") || method.isSynthetic()) continue;
            ids.add("fixture.Reader#" + method.getName());
            AxiomProbes.beginTest(ids.get(ids.size() - 1));
            method.invoke(null, file.toFile());
            AxiomProbes.endTest(ids.get(ids.size() - 1), true, 1);
        }
        assertTrue(ids.size() > 30, ids.toString());
        assertEquals(java.util.Map.of(), AxiomMain.readWitnesses(out, repo).unsealedTests());
        assertFalse(Files.readString(out).contains(File.separator + "scratch"), "scratch files are not recorded at all");
        Path golden = scratch.resolve("base.axg");
        AxiomMain.runSnapshot(repo, out, golden, null);
        assertEquals(Set.of(), selected(golden), "unchanged");

        Files.writeString(file, "longer");
        assertEquals(Set.of("content"), selected(golden));
        Files.writeString(file, "one");
        Path added = Files.writeString(repo.resolve("data/added.txt"), "");
        assertEquals(Set.of("directory", "tree"), selected(golden));
        Files.move(added, repo.resolve("data/sub/added.txt"));
        assertEquals(Set.of("tree"), selected(golden));
        Files.delete(repo.resolve("data/sub/added.txt"));
        Files.createDirectories(repo.resolve("data/build/tmp"));
        assertEquals(Set.of(), selected(golden), "a build directory is not part of the listing");
        Files.writeString(repo.resolve("data/absent.txt"), "");
        assertEquals(Set.of("missing", "directory", "tree"), selected(golden));
        Files.delete(repo.resolve("data/absent.txt"));
        Files.delete(file);
        assertEquals(Set.of("content", "type", "directory", "tree"), selected(golden));
        // The same content through a link: what isSymbolicLink and NOFOLLOW_LINKS answer has changed
        Files.createSymbolicLink(file, Files.writeString(repo.resolve("other.txt"), "one"));
        assertEquals(Set.of("content", "type", "directory", "tree"), selected(golden));
    }

    @Test void whatCannotBeListedOrComparedAgainUnsealsOnlyTheRepositorysOwnCalls() throws Exception {
        AxiomProbes.configureTask(repo.toString(), "test");
        Path classes = Files.createDirectories(repo.resolve("build/classes/java/main"));
        Path generated = Files.writeString(repo.resolve("build/generated.txt"), "x");
        Path data = Files.createDirectories(repo.resolve("data"));
        Path outside = Files.createDirectories(scratch.resolve("link-target"));
        for (boolean own : new boolean[] {true, false}) {
            AxiomProbes.reset();
            Path out = scratch.resolve(own + ".jsonl");
            AxiomProbes.configureOutput(out);
            AxiomProbes.beginTest("fixture.Check#t");
            AxiomProbes.hit(AxiomProbes.registerAtom("M:fixture/Check#t()V"));
            AxiomProbes.recordListing(classes, "DIR", own, "a");
            AxiomProbes.recordFileStat(generated, own, "b");
            AxiomProbes.recordFileStat(repo.resolve("build/not-there.txt"), own, "c");
            AxiomProbes.recordFileMode(data, own, "d");
            AxiomProbes.endTest("fixture.Check#t", true, 1);
            var reasons = AxiomMain.readWitnesses(out, repo).unsealedTests();
            assertEquals(own ? Set.of("DIRECTORY_IN_BUILD_DIR @ a", "FILE_IN_BUILD_DIR @ b", "FILESYSTEM_METADATA @ d") : null,
                    own ? Set.copyOf(reasons.get("fixture.Check#t")) : reasons.get("fixture.Check#t"));
        }
        // A tree that goes on through a link is not walked twice
        Files.createSymbolicLink(data.resolve("more"), outside);
        AxiomProbes.reset();
        Path out = scratch.resolve("tree.jsonl");
        AxiomProbes.configureOutput(out);
        AxiomProbes.beginTest("fixture.Check#t");
        AxiomProbes.recordListing(data, "TREE", true, "e");
        AxiomProbes.endTest("fixture.Check#t", true, 1);
        assertEquals(List.of("DIRECTORY_NOT_TRACKED @ e"),
                AxiomMain.readWitnesses(out, repo).unsealedTests().get("fixture.Check#t"));
    }

    @Test void aLinkOnTheWayToAFileIsPartOfWhatTheTestRead() throws Exception {
        for (String version : List.of("v1", "v2")) {
            Files.writeString(Files.createDirectories(repo.resolve(version)).resolve("rates.txt"), version);
        }
        Path current = Files.createSymbolicLink(repo.resolve("current"), Path.of("v1"));
        AxiomProbes.configureTask(repo.toString(), "test");
        Path out = scratch.resolve("w.jsonl");
        AxiomProbes.configureOutput(out);
        AxiomProbes.beginTest("fixture.Check#t");
        AxiomProbes.recordFileRead(current.resolve("rates.txt"), "a");
        AxiomProbes.endTest("fixture.Check#t", true, 1);
        AxiomProbes.beginTest("fixture.Check#other");
        AxiomProbes.recordFileRead(current + "/../rates.txt", "b"); // not repo/rates.txt if "current" leads elsewhere
        AxiomProbes.endTest("fixture.Check#other", true, 1);
        assertEquals(Set.of("fixture.Check#other"), AxiomMain.readWitnesses(out, repo).unsealedTests().keySet());
        Path golden = scratch.resolve("base.axg");
        AxiomMain.runSnapshot(repo, out, golden, null);
        assertTrue(AxiomMain.computeSelection(repo, golden, null).toSkip().contains("fixture.Check#t"));
        Files.delete(current);
        Files.createSymbolicLink(current, Path.of("v2"));
        assertTrue(AxiomMain.computeSelection(repo, golden, null).toRun().contains("fixture.Check#t"));
    }

    @Test void aProxySelectsItsTestWhenAnInterfaceOrAnAnnotationOnItChanges() throws Exception {
        String api = """
                package fixture;
                import java.lang.annotation.*;
                public class Client {
                    @Retention(RetentionPolicy.RUNTIME) @interface Query { String value(); boolean encoded() default false; }
                    @interface Hint { String value(); }
                    interface Base { @Deprecated(since = "1") String rate(@Hint("h") @Query("currency") String name); }
                    interface Api extends Base { int size(); }
                    public static void call() {
                        Api api = (Api) java.lang.reflect.Proxy.newProxyInstance(Client.class.getClassLoader(),
                                new Class<?>[] {Api.class, Runnable.class}, (p, m, a) ->
                                        m.getParameterAnnotations()[0][0].toString() + m.getAnnotation(Deprecated.class).since());
                        api.rate("x");
                    }
                    public static void control() { }
                }
                """;
        compile("Client", api);
        Class<?> client = load("fixture.Client");
        AxiomProbes.configureContracts(transformer::contractOf);
        Path out = scratch.resolve("w.jsonl");
        AxiomProbes.configureOutput(out);
        for (String test : List.of("call", "control")) {
            AxiomProbes.beginTest("fixture.Client#" + test);
            client.getMethod(test).invoke(null);
            AxiomProbes.endTest("fixture.Client#" + test, true, 1);
        }
        assertEquals(java.util.Map.of(), AxiomMain.readWitnesses(out, repo).unsealedTests());
        Path golden = scratch.resolve("base.axg");
        AxiomMain.runSnapshot(repo, out, golden, null);
        assertEquals(Set.of(), Set.copyOf(AxiomMain.computeSelection(repo, golden, null).toRun()));
        for (String[] edit : new String[][] {{"\"currency\"", "\"code\""}, {"since = \"1\"", "since = \"2\""},
                {"default false", "default true"}, {"int size();", "int size(); int count();"}}) {
            assertTrue(api.contains(edit[0]));
            compile("Client", api.replace(edit[0], edit[1]));
            var changed = AxiomMain.computeSelection(repo, golden, null);
            assertTrue(changed.toRun().contains("fixture.Client#call"), edit[1]);
            assertTrue(changed.toSkip().contains("fixture.Client#control"), edit[1]);
        }
        compile("Client", api.replace("\"h\"", "\"i\""));
        assertEquals(Set.of(), Set.copyOf(AxiomMain.computeSelection(repo, golden, null).toRun()),
                "reflection does not see this annotation");
    }

    @Test void aClassWithoutProbesUnsealsTheTestsFromThereOn() throws Exception {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "fixture/BigTable", null, "java/lang/Object", null);
        var fill = cw.visitMethod(Opcodes.ACC_STATIC, "fill", "()V", null, null);
        fill.visitCode();
        for (int i = 0; i < 65_533; i++) fill.visitInsn(Opcodes.NOP);
        fill.visitInsn(Opcodes.RETURN);
        fill.visitMaxs(0, 0);
        fill.visitEnd();
        cw.visitEnd();
        Path out = scratch.resolve("w.jsonl");
        AxiomProbes.configureOutput(out);
        int atom = AxiomProbes.registerAtom("M:fixture/Check#t()V");
        for (String test : List.of("before", "loads", "after")) {
            AxiomProbes.beginTest("fixture.Check#" + test);
            AxiomProbes.hit(atom);
            if (test.equals("loads")) assertNull(transformer.transform(null, "fixture/BigTable", null, null, cw.toByteArray()));
            AxiomProbes.endTest("fixture.Check#" + test, true, 1);
        }
        var witnesses = AxiomMain.readWitnesses(out, repo);
        String reason = "TRANSFORM_FAILED @ fixture/BigTable (method fill is too large to add probes to)";
        assertEquals(java.util.Map.of("fixture.Check#loads", List.of(reason), "fixture.Check#after", List.of(reason)),
                witnesses.unsealedTests());
        AxiomMain.runSnapshot(repo, out, scratch.resolve("base.axg"), null); // the rest of the capture is good
    }

    @Test void aProxyClassOfANewerJdkDoesNotUnsealAnything() throws Exception {
        for (int version : new int[] {69, 200}) { // Java 25, and one that ASM cannot read
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "fixture/$Proxy12", null, "java/lang/reflect/Proxy", null);
            cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "rate", "()V", null, null).visitEnd();
            cw.visitEnd();
            byte[] bytes = cw.toByteArray();
            bytes[7] = (byte) version;
            Path out = scratch.resolve(version + ".jsonl");
            AxiomProbes.configureOutput(out);
            AxiomProbes.beginTest("fixture.Check#t");
            assertEquals(version == 69, transformer.transform(null, "fixture/$Proxy12", null, null, bytes) != null);
            AxiomProbes.endTest("fixture.Check#t", true, 1);
            assertTrue(Files.readString(out).contains("\"taints\":[]"), Files.readString(out));
        }
    }

    @Test void externalSuiteCanOptOutOfSkipping() throws Exception {
        Path out = scratch.resolve("external.jsonl");
        String old = System.setProperty("axiom.alwaysRun", "true");
        try {
            AxiomProbes.configureOutput(out);
            AxiomProbes.beginTest("RateTest#price");
            AxiomProbes.endTest("RateTest#price", true, 1);
            assertTrue(Files.readString(out).contains("EXTERNAL_STATE"));
        } finally {
            if (old == null) System.clearProperty("axiom.alwaysRun");
            else System.setProperty("axiom.alwaysRun", old);
        }
    }
}
