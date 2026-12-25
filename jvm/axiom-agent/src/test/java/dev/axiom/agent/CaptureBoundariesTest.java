package dev.axiom.agent;

import static org.junit.jupiter.api.Assertions.*;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CaptureBoundariesTest {
    @TempDir Path tmp;
    private final AxiomClassTransformer transformer = new AxiomClassTransformer(List.of("fixture/"), false);

    @AfterEach void clear() { AxiomProbes.reset(); }

    @Test void failedTransformsInvalidateEvenWhenNoTestIsActive() throws Exception {
        for (boolean active : List.of(false, true)) {
            Path out = tmp.resolve(active + ".jsonl");
            AxiomProbes.configureOutput(out);
            if (active) AxiomProbes.beginTest("fixture.Check#read");
            transformer.transform(null, "fixture/Bad", null, null, new byte[0]);
            if (active) AxiomProbes.endTest("fixture.Check#read", true, 1);
            var error = assertThrows(IOException.class, () -> AxiomMain.readWitnesses(out, tmp));
            assertTrue(error.getMessage().contains("TRANSFORM_FAILED:fixture/Bad"));
        }
    }

    @Test void changedInputsCannotHideInATemporaryCheckout() throws Exception {
        Path src = Files.writeString(tmp.resolve("Reader.java"), """
                package fixture;
                import java.io.*;
                import java.nio.file.Files;
                import java.util.Scanner;
                public class Reader {
                    public interface Contract { @Deprecated boolean marked(); }
                    public static void read(File f, String api) throws Exception {
                        switch (api) {
                            case "scanner" -> { try (var s = new Scanner(f)) { s.next(); } }
                            case "random" -> { try (var r = new RandomAccessFile(f, "r")) { r.read(); } }
                            case "exists" -> f.exists();
                            case "list" -> f.getParentFile().listFiles();
                            case "walk" -> { try (var s = Files.walk(f.getParentFile().toPath())) { s.count(); } }
                            case "proxy" -> {
                                Contract apiProxy = (Contract) java.lang.reflect.Proxy.newProxyInstance(
                                        Reader.class.getClassLoader(), new Class[]{Contract.class},
                                        (p,m,a) -> m.isAnnotationPresent(Deprecated.class));
                                if (!apiProxy.marked()) throw new AssertionError();
                            }
                            case "reference" -> { java.util.function.Predicate<File> check = File::exists; check.test(f); }
                        }
                    }
                }
                """);
        var classes = Files.createDirectories(tmp.resolve("build/classes/java/main"));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null,null,null,"-d",classes.toString(),src.toString()));
        byte[] bytes = Files.readAllBytes(classes.resolve("fixture/Reader.class"));
        var cls = new ClassLoader(getClass().getClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                try {
                    byte[] code = Files.readAllBytes(classes.resolve(name.replace('.', '/') + ".class"));
                    return defineClass(name, code, 0, code.length);
                } catch (IOException e) { throw new ClassNotFoundException(name, e); }
            }
            Class<?> load() {
                byte[] result = transformer.transform(this, "fixture/Reader", null, null, bytes);
                return defineClass("fixture.Reader", result, 0, result.length);
            }
        }.load();
        Path f = Files.writeString(tmp.resolve("value.txt"), "one");
        for (String api : List.of("scanner","random","exists","list","walk","proxy","reference","control")) {
            AxiomProbes.reset();
            Path out = tmp.resolve(api + ".jsonl");
            AxiomProbes.configureOutput(out);
            String id = "fixture.Reader#" + api;
            if (api.equals("exists")) Files.delete(f);
            AxiomProbes.beginTest(id);
            cls.getMethod("read", java.io.File.class, String.class).invoke(null,f.toFile(),api);
            AxiomProbes.endTest(id,true,1L);
            if (api.equals("exists")) Files.writeString(f, "one");
            String line = Files.readString(out);
            if (api.equals("control")) assertTrue(line.contains("\"sealed\":true"), line);
            else if (api.equals("scanner") || api.equals("random")) assertTrue(line.contains("FILE|"),line);
            else assertTrue(line.contains("\"sealed\":false"),line);
        }
        Path golden = tmp.resolve("base.axg");
        AxiomMain.runSnapshot(tmp, tmp, golden, null);
        Files.writeString(src, Files.readString(src).replace("@Deprecated ", ""));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null,null,null,"-d",classes.toString(),src.toString()));
        var selection = AxiomMain.computeSelection(tmp, golden, null);
        assertTrue(selection.toRun().contains("fixture.Reader#proxy"));
        assertTrue(selection.toSkip().contains("fixture.Reader#control"));
        Files.writeString(tmp.resolve("extra.txt"), "added");
        Files.writeString(f, "two");
        for (int i = 0; i < 2; i++) {
            if (i == 1) Files.delete(f);
            var changed = AxiomMain.computeSelection(tmp, golden, null);
            for (String api : List.of("scanner","random","exists","list","walk","reference")) {
                assertTrue(changed.toRun().contains("fixture.Reader#" + api), api);
            }
        }
    }

    @Test void anotherClassCanOverwriteATemporaryInputBeforeSnapshot() throws Exception {
        Path out = tmp.resolve("shared.jsonl");
        Path shared = Files.writeString(tmp.resolve("rate"), "one");
        AxiomProbes.configureOutput(out);
        AxiomProbes.beginTest("ReaderTest#read");
        AxiomProbes.recordFileRead(shared, "RateTable#read");
        AxiomProbes.endTest("ReaderTest#read", true, 1);
        AxiomProbes.beginTest("WriterTest#update");
        Files.writeString(shared, "two");
        AxiomProbes.endTest("WriterTest#update", true, 1);
        assertTrue(AxiomMain.readWitnesses(out, tmp).unsealedTests().get("ReaderTest#read")
                .stream().anyMatch(s -> s.contains("FILE_CHANGED_DURING_CAPTURE")));
    }

    @Test void externalSuiteCanOptOutOfSkipping() throws Exception {
        Path out = tmp.resolve("external.jsonl");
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
