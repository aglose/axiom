package dev.axiom.agent;

import static org.junit.jupiter.api.Assertions.*;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** A mapper, a validator or a test reads a class by reflection: no method of it runs, but its declarations count. */
class ReflectedDeclarationsTest {
    @TempDir Path repo;
    @TempDir Path scratch;
    private final AxiomClassTransformer transformer = new AxiomClassTransformer(List.of(), false);
    private ClassLoader loader;

    @BeforeEach void annotation() throws Exception {
        compile("Limit", "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface Limit { int value(); }");
        compile("Hidden", "public @interface Hidden { int value(); }");
        AxiomProbes.reset();
    }

    @AfterEach void clear() {
        AxiomProbes.setCumulative(false);
        AxiomProbes.reset();
    }

    /** Each edit changes what reflection sees of a class whose code no test runs. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "@Limit(1) public class RateTable { }                             | (1)       | (2)",
            "public class RateTable { @Limit(1) int rate; }                   | (1)       | (2)",
            "public class RateTable { @Limit(1) static int rate; }            | (1)       | (2)",
            "public class RateTable { int rate; }                             | int rate; | int rate; int tax;",
            "public class RateTable { int rate; }                             | int rate  | int cost",
            "public class RateTable { int rate; int tax; }                    | int rate; int tax; | int tax; int rate;",
            "public class RateTable { java.util.List<Integer> rates; }        | Integer   | Long",
            "public class RateTable { void set(int rate) { } }                | int rate  | int cost",
            "public class RateTable { void set(@Limit(1) int rate) { } }      | (1)       | (2)",
            "public class RateTable { @Limit(1) int rate() { return 1; } }    | (1)       | (2)",
            "public class RateTable { int rate() { return 1; } }              | 1; } }    | 1; } int tax() { return 1; } }",
            "public class RateTable { java.util.List<Integer> all() { return null; } } | Integer | Long",
            "public class RateTable { void all() throws java.io.IOException { } } | java.io.IOException | java.sql.SQLException",
            "public enum RateTable { @Limit(1) LOW }                          | (1)       | (2)",
            "public record RateTable(@Limit(1) int rate) { }                  | (1)       | (2)",
            "public class RateTable implements java.io.Serializable, Cloneable { } | java.io.Serializable, Cloneable | Cloneable, java.io.Serializable",
            "public class RateTable { static class A { } }                    | class A { } | class A { } static class B { }",
    })
    void anEditOnlyReflectionSeesSelectsTheTestThatLoadedTheClass(String source, String before, String after) throws Exception {
        assertTrue(source.contains(before), source);
        compile("RateTable", source);
        compile("Reader", "public class Reader { public static void other() { }\n"
                + " public static void rates() throws Exception { Class.forName(\"fixture.\" + \"RateTable\", false, Reader.class.getClassLoader()).getDeclaredFields(); } }");
        // forName records its class by itself: what counts here is the hash
        Path golden = capture("Reader", "rates", "other");
        compile("RateTable", source.replace(before, after));
        assertEquals(Set.of("rates"), selected(golden));
    }

    @Test void aValueTooLongForWriteUtfCounts() throws Exception {
        compile("Doc", "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface Doc { String value(); }");
        String source = "public class RateTable { @Doc(\"" + "a".repeat(65_530) + "\") int rate; }";
        compile("RateTable", source);
        compile("Reader", "public class Reader { public static void rates() { RateTable.class.getDeclaredFields(); } }");
        Path golden = capture("Reader", "rates");
        compile("RateTable", source.replace("aa\")", "ab\")"));
        assertEquals(Set.of("rates"), selected(golden));
    }

    @Test void whatReflectionCannotSeeSelectsNothing() throws Exception {
        String source = "public class RateTable { @Hidden(1) int rate; @Hidden(1) void set(@Hidden(1) int rate) { } }";
        compile("RateTable", source);
        compile("Reader", "public class Reader { public static void rates() { RateTable.class.getDeclaredFields(); } }");
        Path golden = capture("Reader", "rates");
        compile("RateTable", "\n\n" + source.replace("(1)", "(2)"));
        assertEquals(Set.of(), selected(golden));
    }

    @Test void aClassThatIsOnlyLoadedCounts() throws Exception {
        compile("PriceList", "public class PriceList { @Limit(1) public int price; }");
        compile("Order", "public class Order { public PriceList prices; }");
        compile("Reader", "public class Reader { public static void other() { }\n"
                + " public static void order() throws Exception { Order.class.getField(\"prices\").getType().getField(\"price\"); } }");
        Path golden = capture("Reader", "order", "other");
        compile("PriceList", "public class PriceList { @Limit(2) public int price; }");
        assertEquals(Set.of("order"), selected(golden));
    }

    @Test void aLibraryCanKeepWhatItReadForLaterTests() throws Exception {
        compile("PriceList", "public class PriceList { @Limit(1) public int price; }");
        compile("Order", "public class Order { public PriceList prices; }");
        compile("Reader", "public class Reader { public static void early() { }\n"
                + " public static void order() throws Exception { Order.class.getField(\"prices\").getType().getField(\"price\"); }\n"
                + " public static void later() { } }");
        AxiomProbes.setCumulative(true);
        Path golden = capture("Reader", "early", "order", "later");
        compile("PriceList", "public class PriceList { @Limit(2) public int price; }");
        assertEquals(Set.of("order", "later"), selected(golden));
    }

    @Test void whatAFixtureLoadsCountsForItsClass() throws Exception {
        compile("PriceList", "public class PriceList { public int price; }");
        compile("Reader", "public class Reader { public static void a() { } public static void b() { } }");
        compile("Other", "public class Other { public static void c() { } }");
        loader = loader();
        Path out = scratch.resolve("w.jsonl");
        AxiomProbes.configureOutput(out);
        Class<?> reader = loader.loadClass("fixture.Reader");
        Class<?> other = loader.loadClass("fixture.Other");
        AxiomProbes.beginPlan();
        loader.loadClass("fixture.PriceList");
        for (String t : List.of("a", "b")) run(reader, t);
        run(other, "c");
        AxiomProbes.endPlan();
        Path golden = scratch.resolve("base.axg");
        AxiomMain.runSnapshot(repo, out, golden, null);
        compile("PriceList", "public class PriceList { public int cost; }");
        assertEquals(Set.of("a", "b"), selected(golden));
    }

    /** Its base class loads after it, and its nested class later still. */
    @Test void aClassWhoseTestsAreInheritedOrNestedIsATestClass() throws Exception {
        String junit = "org.junit.jupiter.api.";
        compile("Contract", "public abstract class Contract { @" + junit + "Nested class Shared { @" + junit + "Test void one() { } } }");
        compile("Rounds", "public interface Rounds { @" + junit + "Test default void rounds() { } }");
        String[] heirs = {"public class FeeTest extends Contract { }", "public class TaxTest implements Rounds { }",
                "public class NetTest { @" + junit + "Nested class Deep extends Contract { } }", "public class Plain { }"};
        String[] names = {"FeeTest", "TaxTest", "NetTest", "Plain"};
        for (int i = 0; i < heirs.length; i++) compile(names[i], heirs[i]);
        compile("PricesTest", "public class PricesTest { @" + junit + "Test public void prices() { } }");
        AxiomProbes.setCumulative(true);
        loader = loader();
        for (String name : names) loader.loadClass("fixture." + name);
        Class<?> prices = loader.loadClass("fixture.PricesTest");
        AxiomProbes.beginPlan();
        AxiomProbes.beginTest("fixture.PricesTest#prices");
        prices.getMethod("prices").invoke(prices.getConstructor().newInstance());
        List<String> atoms = AxiomProbes.endTest("fixture.PricesTest#prices", true, 1);
        assertEquals(List.of("H:fixture/Plain", "H:fixture/PricesTest"), atoms.stream().filter(a -> a.startsWith("H:")).toList());
    }

    /** JUnit 4 computes the parameters of all classes before the first test runs. */
    @Test void whatRepositoryCodeLoadsDuringDiscoveryCounts() throws Exception {
        compile("PriceList", "public class PriceList { public int price; }");
        compile("Unused", "public class Unused { public int price; }");
        compile("Order", "public class Order { public PriceList prices; }");
        compile("Reader", "public class Reader { public static void a() { } public static void data() throws Exception {\n"
                + " Order.class.getField(\"prices\").getType().getFields(); } }");
        loader = loader();
        Path out = scratch.resolve("w.jsonl");
        AxiomProbes.configureOutput(out);
        Class<?> reader = loader.loadClass("fixture.Reader");
        loader.loadClass("fixture.Unused");
        reader.getMethod("data").invoke(null);
        AxiomProbes.beginPlan();
        run(reader, "a");
        AxiomProbes.endPlan();
        Path golden = scratch.resolve("base.axg");
        AxiomMain.runSnapshot(repo, out, golden, null);
        compile("Unused", "public class Unused { public int cost; }");
        assertEquals(Set.of(), selected(golden));
        compile("PriceList", "public class PriceList { public int cost; }");
        assertEquals(Set.of("a"), selected(golden));
    }

    @Test void aClassNestedInATestClassCountsForThatClass() throws Exception {
        String rates = "public class RatesTest { public static class Row { public int rate; }\n"
                + " @org.junit.jupiter.api.Test public void rates() { } }";
        compile("RatesTest", rates);
        compile("PricesTest", "public class PricesTest { @org.junit.jupiter.api.Test public void prices() { } }");
        for (boolean cumulative : new boolean[] {true, false}) {
            AxiomProbes.reset();
            AxiomProbes.setCumulative(cumulative);
            loader = loader();
            Path out = scratch.resolve(cumulative + ".jsonl");
            AxiomProbes.configureOutput(out);
            Class<?> ratesTest = loader.loadClass("fixture.RatesTest");
            ratesTest.getDeclaredClasses();
            Class<?> pricesTest = loader.loadClass("fixture.PricesTest");
            AxiomProbes.beginPlan();
            run(pricesTest, "prices");
            run(ratesTest, "rates");
            AxiomProbes.endPlan();
            Path golden = scratch.resolve(cumulative + ".axg");
            AxiomMain.runSnapshot(repo, out, golden, null);
            assertEquals(Set.of(), selected(golden));
            compile("RatesTest", rates.replace("int rate;", "int cost;"));
            assertEquals(Set.of("rates"), selected(golden));
            compile("RatesTest", rates);
        }
    }

    /** The generated class changes with every string that is added: its tests depend on the keys they read. */
    @Test void theAccessorsOfComposeResourcesAreNotCountedAsAWhole() throws Exception {
        String res = "package fixture.generated.resources; public class String0 {\n"
                + " public static class StringResource { } public static StringResource getTitle() { return null; } }";
        compileRaw("generated/resources/String0", res);
        compile("Reader", "public class Reader { public static void title() { fixture.generated.resources.String0.class.getName();"
                + " fixture.generated.resources.String0.getTitle(); } }");
        AxiomProbes.setCumulative(true);
        loader = loader();
        AxiomProbes.beginTest("fixture.Reader#title");
        loader.loadClass("fixture.Reader").getMethod("title").invoke(null);
        List<String> atoms = AxiomProbes.endTest("fixture.Reader#title", true, 1);
        assertTrue(atoms.contains("H:fixture/Reader") && atoms.contains("R:compose:title"), atoms::toString);
        assertFalse(atoms.contains("H:fixture/generated/resources/String0"), atoms::toString);
    }

    /** JUnit loads the test classes of a JVM before it runs the first test. */
    @Test void testClassesFoundTogetherDoNotDependOnEachOther() throws Exception {
        String rates = "public class RatesTest { @org.junit.jupiter.api.Test public void rates() { } }";
        String prices = "public class PricesTest { @org.junit.jupiter.api.Test public void prices() { } }";
        String names = "public class NamesTest { @org.junit.jupiter.api.Test public void names() { RatesTest.class.getDeclaredMethods(); } }";
        compile("RatesTest", rates);
        compile("PricesTest", prices);
        compile("NamesTest", names);
        AxiomProbes.setCumulative(true);
        loader = loader();
        Path out = scratch.resolve("w.jsonl");
        AxiomProbes.configureOutput(out);
        Class<?>[] found = {loader.loadClass("fixture.PricesTest"), loader.loadClass("fixture.RatesTest"), loader.loadClass("fixture.NamesTest")};
        AxiomProbes.beginPlan();
        run(found[0], "prices");
        run(found[2], "names");
        AxiomProbes.endPlan();
        AxiomProbes.reset();
        AxiomProbes.setCumulative(true);
        run(loader().loadClass("fixture.RatesTest"), "rates");
        Path golden = scratch.resolve("base.axg");
        AxiomMain.runSnapshot(repo, out, golden, null);
        assertEquals(Set.of(), selected(golden));
        compile("RatesTest", rates.replace("{ @org", "{ int field; @org"));
        assertEquals(Set.of("rates", "names"), selected(golden), "a class literal is a use of the class");
        compile("RatesTest", rates.replace("@org", "@Limit(1) @org"));
        assertFalse(selected(golden).contains("prices"));
        assertTrue(selected(golden).contains("rates"));
    }

    private Path capture(String name, String... tests) throws Exception {
        loader = loader();
        Path out = scratch.resolve("w.jsonl");
        AxiomProbes.configureOutput(out);
        Class<?> type = loader.loadClass("fixture." + name);
        AxiomProbes.beginPlan();
        for (String test : tests) run(type, test);
        AxiomProbes.endPlan();
        Path golden = scratch.resolve("base.axg");
        AxiomMain.runSnapshot(repo, out, golden, null);
        assertEquals(Set.of(), selected(golden));
        return golden;
    }

    private static void run(Class<?> type, String test) throws Exception {
        String id = type.getName() + "#" + test;
        var method = type.getMethod(test);
        AxiomProbes.beginTest(id);
        method.invoke(java.lang.reflect.Modifier.isStatic(method.getModifiers()) ? null : type.getConstructor().newInstance());
        AxiomProbes.endTest(id, true, 1);
    }

    private Set<String> selected(Path golden) throws Exception {
        Set<String> out = new TreeSet<>();
        for (String id : AxiomMain.computeSelection(repo, golden, null).toRun()) out.add(id.substring(id.indexOf('#') + 1));
        return out;
    }

    private ClassLoader loader() {
        Path classes = repo.resolve("build/classes/java/main");
        return new ClassLoader(getClass().getClassLoader()) {
            @Override protected java.net.URL findResource(String name) {
                try {
                    return Files.exists(classes.resolve(name)) ? classes.resolve(name).toUri().toURL() : null;
                } catch (java.net.MalformedURLException e) {
                    throw new IllegalStateException(e);
                }
            }

            @Override protected Class<?> findClass(String type) throws ClassNotFoundException {
                String file = type.replace('.', '/');
                try {
                    byte[] raw = Files.readAllBytes(classes.resolve(file + ".class"));
                    byte[] probed = transformer.transform(this, file, null, null, raw);
                    byte[] bytes = probed != null ? probed : raw;
                    return defineClass(type, bytes, 0, bytes.length);
                } catch (IOException e) {
                    throw new ClassNotFoundException(type, e);
                }
            }
        };
    }

    private void compile(String name, String source) throws Exception {
        compileRaw(name, "package fixture; " + source);
    }

    private void compileRaw(String name, String source) throws Exception {
        Path src = repo.resolve("src/main/java/fixture").resolve(name + ".java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, source);
        Path classes = Files.createDirectories(repo.resolve("build/classes/java/main"));
        String junit = Path.of(Test.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-parameters",
                "-cp", junit + File.pathSeparator + classes, "-d", classes.toString(), src.toString()));
    }
}
