package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.cli.AxiomMain;
import dev.axiom.runner.AxiomRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests that a class gets from a superclass or an interface, from the capture to the filtered build and
 * {@code axiom run}. The id of an inherited {@code @Nested} test does not name the class that runs it.
 */
class InheritedNestedTest {
    private static final String ONE = "prices.Contract$Shared#one";
    private static final String DEEP = "prices.Contract$Shared$Deep#deep";
    private static final String REMOTE = "library.LibraryContract$Remote#remote";
    private static final String FEE = "class FeeTest { @Test void fee() {} int value() { return 2; }"
            + " @Nested class Local { @Test void local() {} int value() { return 2; } } }";
    private static final String PRICE = "class PriceContractTest extends MidContract { int value() { return new PriceList().price(); } }";

    @TempDir Path root;
    private Path manifest;
    private Path golden;

    @ParameterizedTest
    @ValueSource(strings = {"-Daxiom.classesPerJvm=1", "-Daxiom.classesPerJvm=4"})
    void aClassThatChangesWhatItInheritsRunsTheInheritedTests(String sharing) throws Exception {
        fixture();
        capture(sharing);
        assertEquals(Set.of(), select(), "nothing changed");

        // A change that breaks nothing: the build and the runner both run the inherited tests and pass
        write("shop/src/main/java/prices/PriceList.java", "package prices; public class PriceList { public int price() { return Integer.parseInt(\"1\"); } }");
        Set<String> selected = select();
        assertTrue(selected.containsAll(Set.of(ONE, DEEP, REMOTE, "prices.PriceContractTest#positive")), selected.toString());
        // LibraryTest has no result of its own for the strict build to miss
        assertFalse(filtered().build().getOutput().contains("Gradle did not report"));
        assertTrue(ran().containsAll(Set.of(ONE, DEEP, REMOTE, "prices.PriceContractTest#positive")), ran().toString());
        AxiomRunner.RunSummary run = run(ONE, DEEP, REMOTE);
        assertEquals(0, run.failed(), run.failures().toString());
        // PriceContractTest and TaxContractTest pass the first two, LateTest is disabled
        assertEquals(List.of(5, 2), List.of(run.passed(), run.skipped()));
        write("shop/src/main/java/prices/PriceList.java", "package prices; public class PriceList { public int price() { return 1; } }");

        // FeeTest was there before, and its value is wrong for all of these
        breaks("FeeTest", FEE.replace("FeeTest", "FeeTest extends MidContract"), ONE, DEEP, "prices.FeeTest#positive");
        breaks("FeeTest", FEE.replace("FeeTest", "FeeTest implements RoundsToo").replace("int value", "public int value"),
                "prices.FeeTest#rounds");
        breaks("FeeTest", FEE.replace("Local", "Local extends MidContract"), ONE, DEEP, "prices.FeeTest$Local#positive");
        breaks("FeeTest", FEE.replace("FeeTest", "FeeTest extends library.LibraryContract").replace("int value", "public int value"),
                REMOTE);
        test("FeeTest", FEE);
        breaks("LateTest", "class LateTest extends Contract { int value() { return 2; } }", ONE, DEEP, "prices.LateTest#positive");
        test("LateTest", "@Disabled class LateTest extends Contract { int value() { return 2; } }");

        if (sharing.endsWith("=1")) {
            test("FeeTest", FEE.replace("FeeTest", "FeeTest extends MidContract"));
            assertFalse(select().contains("prices.OtherTest#other"), "only what the change can affect");
            test("FeeTest", FEE);
        }

        // One class stops: the other one still runs the tests. Then nothing does, and nothing is asked for
        test("PriceContractTest", "class PriceContractTest { @Test void own() {} }");
        selected = select();
        assertTrue(selected.containsAll(Set.of(ONE, DEEP)), selected.toString());
        filtered().build();
        assertTrue(ran().contains(ONE), ran().toString());
        for (String heir : List.of("TaxContractTest", "LateTest")) test(heir, "class " + heir + " { @Test void own() {} }");
        selected = select();
        assertFalse(selected.contains(ONE) || selected.contains(DEEP), selected.toString());
        assertTrue(selected.contains("prices.TaxContractTest#own"), selected.toString());
        filtered().build();
    }

    /**
     * The class between the contract and the test class is in no test class directory: another module has it, or
     * the test task leaves its package out. Each time alone and with a test class that extends the contract itself.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aClassInBetweenNeedNotBeATestClass(boolean directHeir) throws Exception {
        fixture();
        write("settings.gradle", "include 'library', 'shop', 'kit', 'stock'\n");
        Files.writeString(root.resolve("shop/build.gradle"), "test { exclude '**/support/**' }\n"
                + "configurations { contracts }\ntasks.register('contractsJar', Jar) { archiveClassifier = 'tests'; from sourceSets.test.output }\n"
                + "artifacts { contracts contractsJar }\n", java.nio.file.StandardOpenOption.APPEND);
        write("kit/build.gradle", "plugins { id 'java-library' }\n"
                + "dependencies { api project(':library'); api project(path: ':shop', configuration: 'contracts') }\n");
        write("stock/build.gradle", "plugins { id 'java' }\ndependencies { testImplementation project(':kit') }\n"
                + "test { useJUnitPlatform() }\n");
        String nested = "@Nested public class Shared { @Test void one() { Assertions.assertEquals(1, value()); } } }";
        for (String cls : List.of("KitBase", "SupportBase")) {
            test(cls, "public abstract class " + cls + " { protected abstract int value(); " + nested);
            if (directHeir) test(cls + "Test", "class " + cls + "Test extends " + cls + " { protected int value() { return 1; } }");
        }
        write("kit/src/main/java/kit/KitContract.java", "package kit; public abstract class KitContract extends prices.KitBase {}");
        write("stock/src/main/java/stock/Stock.java", "package stock; public class Stock { public static int count() { return 1; } }");
        write("stock/src/test/java/stock/StockTest.java",
                "package stock; class StockTest extends kit.KitContract { protected int value() { return Stock.count(); } }");
        write("shop/src/test/java/support/Support.java", "package support; public abstract class Support extends prices.SupportBase {}");
        test("SupportedTest", "class SupportedTest extends support.Support { protected int value() { return new PriceList().price(); } }");

        // A condition on a class that inherits: its own recorded run counts, one that can be another's does not
        String on = "@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = \"PATH\", matches = \".*\") ";
        for (String cls : List.of("Sole", "Pair", "Twice", "Itself")) {
            test(cls, (cls.equals("Itself") ? "class " : "abstract class ") + cls + " { int value() { return 1; } " + nested);
        }
        test("SoleTest", on + "class SoleTest extends Sole {}");
        test("PairTest", on + "class PairTest extends Pair {}");
        test("OtherPairTest", "class OtherPairTest extends Pair {}");
        test("TwiceTest", "class TwiceTest { @Nested class A extends Twice {} " + on + "@Nested class B extends Twice {} }");
        test("ItselfTest", on + "class ItselfTest extends Itself {}");
        capture("-Daxiom.classesPerJvm=1");
        Set<String> always = Set.of("prices.Pair$Shared#one", "prices.Twice$Shared#one", "prices.Itself$Shared#one");
        assertEquals(always, select(), "nothing changed");

        String kit = "prices.KitBase$Shared#one";
        String support = "prices.SupportBase$Shared#one";
        write("stock/src/main/java/stock/Stock.java", "package stock; public class Stock { public static int count() { return 2 - 1 * Integer.parseInt(\"1\"); } }");
        assertTrue(select().contains(kit), "a change that breaks nothing");
        filtered().build();
        AxiomRunner.RunSummary run = run(kit);
        assertEquals(List.of(directHeir ? 2 : 1, 0), List.of(run.passed(), run.failed()), run.failures().toString());

        write("stock/src/main/java/stock/Stock.java", "package stock; public class Stock { public static int count() { return 2; } }");
        fails(kit, "StockTest");
        write("stock/src/main/java/stock/Stock.java", "package stock; public class Stock { public static int count() { return 1; } }");
        write("shop/src/main/java/prices/PriceList.java", "package prices; public class PriceList { public int price() { return 2; } }");
        fails(support, "SupportedTest");
    }

    private void fails(String test, String cls) throws Exception {
        assertTrue(select().contains(test));
        filtered("--continue").buildAndFail();
        assertTrue(ran().contains(test), ran().toString());
        AxiomRunner.RunSummary run = run(test);
        assertEquals(1, run.failed(), run.toString());
        assertTrue(run.failures().toString().contains(cls), run.failures().toString());
        assertFalse(run.failures().toString().contains("discovered 0 tests"), run.failures().toString());
    }

    /** After this edit, the selection has the tests, and the filtered build and the runner fail as a full build does. */
    private void breaks(String cls, String source, String... tests) throws Exception {
        test(cls, source);
        Set<String> selected = select();
        assertTrue(selected.containsAll(List.of(tests)), source + ": " + selected);
        filtered("--continue").buildAndFail();
        assertTrue(ran().containsAll(List.of(tests)), source + ": " + ran());
        for (String test : tests) {
            AxiomRunner.RunSummary run = run(test);
            assertTrue(run.failed() > 0 && run.failures().toString().contains(cls), test + ": " + run);
            assertFalse(run.failures().toString().contains("discovered 0 tests"), run.failures().toString());
        }
    }

    private AxiomRunner.RunSummary run(String... ids) throws Exception {
        return AxiomRunner.run(manifest, List.of(ids), golden, 2);
    }

    private Set<String> select() throws Exception {
        gradle("testClasses").build();
        assertEquals(0, AxiomMain.runCli("select", "--repo", root.toString(), "--golden", golden.toString(),
                "--manifest", manifest.toString(), "--out", root.resolve("ids").toString(),
                "--gradle-filter-out", root.resolve("filter").toString()));
        return new TreeSet<>(Files.readAllLines(root.resolve("ids")));
    }

    private GradleRunner filtered(String... args) {
        List<String> all = new ArrayList<>(List.of("-I", script("filter"), "-Daxiom.selected.file=" + root.resolve("filter"),
                "-Daxiom.filter.strict=true", "cleanTest", "test"));
        all.addAll(List.of(args));
        return gradle(all.toArray(new String[0]));
    }

    /** {@code class#name} of the test cases in Gradle's reports. */
    private Set<String> ran() throws Exception {
        Set<String> ids = new TreeSet<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : files.filter(f -> f.toString().contains("test-results") && f.toString().endsWith(".xml")).toList()) {
                var m = Pattern.compile("<testcase name=\"([^\"(]*)[^\"]*\" classname=\"([^\"]*)\"").matcher(Files.readString(f));
                while (m.find()) ids.add(m.group(2) + "#" + m.group(1));
            }
        }
        return ids;
    }

    private void capture(String sharing) throws Exception {
        Path dir = Files.createDirectories(root.resolve("home/libexec"));
        Files.copy(Path.of(System.getProperty("axiom.test.agentJar")), dir.resolve("axiom-agent-all.jar"));
        Files.copy(Path.of(System.getProperty("axiom.test.bootJar")), dir.resolve("axiom-boot.jar"));
        manifest = root.resolve("manifest");
        golden = root.resolve("golden.axg");
        gradle("-I", script("shadow"), "-I", script("export"), "-Daxiom.home=" + dir.getParent(), sharing,
                "-Daxiom.out=" + root.resolve("w"), "-Daxiom.manifest=" + manifest, "test", "axiomExportClasspath").build();
        AxiomMain.runSnapshot(root, root.resolve("w"), golden, null, null, true, manifest);
        if (sharing.endsWith("=1")) {
            Path packed = root.resolve("golden.axb"); // the store that promotion and the CI action use
            assertEquals(0, AxiomMain.runCli("pack", "--golden", golden.toString(), "--out", packed.toString()));
            golden = packed;
        }
    }

    private GradleRunner gradle(String... args) {
        // Each build follows an edit at once: on a busy machine, watching the files can tell Gradle of it too late
        List<String> command = new ArrayList<>(List.of("--configuration-cache", "--offline", "--max-workers=2", "--no-watch-fs"));
        command.addAll(List.of(args));
        return GradleRunner.create().withProjectDir(root.toFile()).withArguments(command);
    }

    private static String script(String name) {
        return Path.of(System.getProperty("axiom.test.initScripts"), "axiom-" + name + ".init.gradle.kts").toString();
    }

    private void test(String cls, String source) throws Exception {
        write("shop/src/test/java/prices/" + cls + ".java", "package prices; import org.junit.jupiter.api.*;\n" + source);
    }

    private void write(String file, String text) throws Exception {
        Path path = root.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    private void fixture() throws Exception {
        write("settings.gradle", "include 'library', 'shop'\n");
        List<String> jars = new ArrayList<>();
        for (String cls : List.of("org.junit.jupiter.api.Test", "org.junit.jupiter.engine.JupiterTestEngine",
                "org.junit.platform.engine.TestEngine", "org.junit.platform.commons.JUnitException",
                "org.junit.platform.launcher.Launcher", "org.opentest4j.AssertionFailedError")) {
            jars.add(Path.of(Class.forName(cls).getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        }
        String files = jars.stream().map(j -> "'" + j + "'").collect(Collectors.joining(", "));
        write("library/build.gradle", "plugins { id 'java-library' }\ndependencies { api files(" + files + ") }\n");
        write("library/src/main/java/library/LibraryContract.java", """
                package library;
                import org.junit.jupiter.api.*;
                public abstract class LibraryContract {
                    public abstract int value();
                    @Nested class Remote { @Test void remote() { Assertions.assertEquals(1, value()); } }
                }
                """);
        write("shop/build.gradle", "plugins { id 'java' }\ndependencies { testImplementation project(':library') }\n"
                + "test { useJUnitPlatform() }\n");
        write("shop/src/main/java/prices/PriceList.java", "package prices; public class PriceList { public int price() { return 1; } }");
        test("Contract", """
                abstract class Contract {
                    abstract int value();
                    @Test void positive() { Assertions.assertEquals(1, value()); }
                    @Nested class Shared {
                        @Test void one() { Assertions.assertEquals(1, value()); }
                        @Nested class Deep { @Test void deep() { Assertions.assertEquals(1, value()); } }
                    }
                }
                """);
        test("MidContract", "abstract class MidContract extends Contract {}");
        test("Rounds", "interface Rounds { int value(); @Test default void rounds() { Assertions.assertEquals(1, value()); } }");
        test("RoundsToo", "interface RoundsToo extends Rounds {}");
        test("PriceContractTest", PRICE);
        test("TaxContractTest", "class TaxContractTest extends Contract { int value() { return 1; } }");
        test("LateTest", "@Disabled class LateTest extends Contract { int value() { return 2; } }");
        test("FeeTest", FEE);
        test("LibraryTest", "class LibraryTest extends library.LibraryContract { public int value() { return new PriceList().price(); } }");
        test("OtherTest", "class OtherTest { @Test void other() {} }");
    }
}
