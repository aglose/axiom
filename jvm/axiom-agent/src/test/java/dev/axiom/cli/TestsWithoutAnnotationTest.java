package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.runner.AxiomRunner;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** New tests and extensions that no {@code @Test} gives away. */
class TestsWithoutAnnotationTest {
    @TempDir Path temp;
    private Path repo;
    private Path classes;
    private Path library;
    private Path manifest;
    private Path golden;
    private String junit;

    @BeforeEach void baseline() throws Exception {
        repo = temp.resolve("repo");
        classes = Files.createDirectories(repo.resolve("app/build/classes/java/test"));
        library = Files.createDirectories(temp.resolve("library"));
        junit = Path.of(org.junit.Test.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        compile(library, "AutoScan", "package io.kotest.core.annotation; public @interface AutoScan {}");
        compile(library, "AbstractProjectConfig", "package io.kotest.core.config; public class AbstractProjectConfig {}");
        compile(library, "FeatureMetadata", "package org.spockframework.runtime.model; public @interface FeatureMetadata { String name(); }");
        compile(library, "Specification", "package spock.lang; @org.junit.runner.RunWith(org.junit.runners.JUnit4.class) public class Specification {}");
        compile(classes, "RateTest", "package prices; public class RateTest { @org.junit.Test public void rate() {} }");
        compile(classes, "PriceCase", "package prices; public abstract class PriceCase extends junit.framework.TestCase { public void testPrice() {} }");
        compile(classes, "Discount", "package prices; public class Discount {}");
        manifest = temp.resolve("classpaths.tsv");
        Files.writeString(manifest, ":app\ttest\t" + repo.resolve("app") + "\t"
                + String.join(File.pathSeparator, classes.toString(), library.toString(), junit) + "\t\t\n");
        Path witnesses = Files.createDirectories(temp.resolve("witness"));
        Files.writeString(witnesses.resolve("app.jsonl"),
                "{\"test\":\"prices.RateTest#rate\",\"task_dir\":\"" + repo.resolve("app") + "\",\"task_name\":\"test\",\"passed\":true,"
                        + "\"capture_v\":5,\"cumulative\":true,\"rec_v\":2,\"duration_us\":1,\"sealed\":true,\"taints\":[],"
                        + "\"static_writes\":[],\"lookups\":[],\"atoms\":[\"H:prices/RateTest\",\"M:prices/RateTest#rate()V\"]}\n");
        golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnesses, golden, null, null, true, manifest);
    }

    @Test void aCustomRunnerWithNoDeclaredTestsRunsAsAClass() throws Exception {
        compile(classes, "Fees", """
                package prices;
                @org.junit.runner.RunWith(org.junit.runners.Suite.class)
                @org.junit.runners.Suite.SuiteClasses(RateTest.class)
                public class Fees {}
                """);
        assertEquals(Set.of("prices.Fees"), selectedNew());
        AxiomMain.runSnapshot(repo, temp.resolve("witness"), golden, null, null, true, manifest);
        assertEquals(Set.of("prices.Fees"), selectedNew());
    }

    @Test void newJUnit3TestsAreSelected() throws Exception {
        compile(classes, "FeeTest", """
                package prices;
                public class FeeTest extends PriceCase {
                    public void testFee() {}
                    public static void testStatic() {}
                    void testHidden() {}
                    public void check() {}
                }
                """);
        compile(classes, "PlainTable", "package prices; public class PlainTable { public void testTable() {} }");
        // Its runner looks for @Test only
        compile(classes, "RunnerTest", """
                package prices;
                @org.junit.runner.RunWith(org.junit.runners.JUnit4.class)
                public class RunnerTest extends PriceCase { public void testLeftOver() {} }
                """);
        assertEquals(Set.of("prices.FeeTest#testFee", "prices.FeeTest#testPrice", "prices.FeeTest#testStatic"), selectedNew());
    }

    /** {@code @Deprecated} and Android's {@code @SmallTest} say nothing about whether JUnit 3 runs a method. */
    @Test void newJUnit3TestsWithAnnotationsAreSelected() throws Exception {
        compile(classes, "NotedCase",
                "package prices; public abstract class NotedCase extends PriceCase { @Deprecated public void testNoted() {} }");
        compile(classes, "FeeTest", """
                package prices;
                public class FeeTest extends NotedCase {
                    @Deprecated public void testFee() {}
                    @Deprecated public static void testStatic() {}
                    @Deprecated void testHidden() {}
                    @Deprecated public void testArgument(int fee) {}
                    @Deprecated public void check() {}
                }
                """);
        compile(classes, "PlainTable", "package prices; public class PlainTable { @Deprecated public void testTable() {} }");
        assertEquals(Set.of("prices.FeeTest#testFee", "prices.FeeTest#testNoted", "prices.FeeTest#testPrice",
                "prices.FeeTest#testStatic"), selectedNew());
    }

    @Test void testsAddedToAKnownJUnit3TestCaseAreSelected() throws Exception {
        compile(classes, "FeeTest", "package prices; public class FeeTest extends PriceCase {}");
        AxiomMain.runSnapshot(repo, temp.resolve("witness"), golden, null, null, true, manifest);
        compile(classes, "FeeTest", """
                package prices; public class FeeTest extends PriceCase {
                    @Deprecated public void testNoted() {}
                    public static void testStatic() {}
                }
                """);
        assertTrue(selected().containsAll(Set.of("prices.FeeTest#testNoted", "prices.FeeTest#testStatic")));
    }

    @Test void newFeaturesOfSpock1AreSelected() throws Exception {
        compile(classes, "FeeSpec", """
                package prices;
                public class FeeSpec extends spock.lang.Specification {
                    @org.spockframework.runtime.model.FeatureMetadata(name = "a fee") public void $spock_feature_0_0() {}
                }
                """);
        assertEquals(Set.of("prices.FeeSpec#a fee"), selectedNew());
    }

    @Test void aClassThatKotestStartsToApplyToEverySpecSelectsEveryTest() throws Exception {
        assertEquals(Set.of(), selected());
        compile(classes, "Discount", "package prices; @io.kotest.core.annotation.AutoScan public class Discount {}");
        var result = AxiomMain.computeSelection(repo, golden, null, AxiomRunner.readManifest(manifest));
        assertEquals(Set.of("prices.RateTest#rate"), result.toRun());
        assertTrue(result.reasons().get("prices.RateTest#rate").stream().anyMatch(r -> r.startsWith("NEVER_RECORDED:")));
        compile(classes, "Discount", "package prices; public class Discount extends io.kotest.core.config.AbstractProjectConfig {}");
        assertEquals(Set.of("prices.RateTest#rate"), selected());
        compile(classes, "Discount", "package prices; @io.kotest.core.annotation.AutoScan"
                + " public class Discount extends io.kotest.core.config.AbstractProjectConfig {}");
        assertEquals(Set.of("prices.RateTest#rate"), selected());
        AxiomMain.runSnapshot(repo, temp.resolve("witness"), golden, null, null, true, manifest);
        assertEquals(Set.of(), selected());
    }

    /** Without the known test, which a change to the classes of its task may select too. */
    private Set<String> selectedNew() throws Exception {
        Set<String> out = new TreeSet<>(selected());
        out.remove("prices.RateTest#rate");
        return out;
    }

    private Set<String> selected() throws Exception {
        return Set.copyOf(AxiomMain.computeSelection(repo, golden, null, AxiomRunner.readManifest(manifest)).toRun());
    }

    private void compile(Path into, String name, String source) throws Exception {
        Path file = Files.writeString(Files.createDirectories(temp.resolve("src")).resolve(name + ".java"), source);
        String classpath = String.join(File.pathSeparator, junit, library.toString(), classes.toString());
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                List.of("-proc:none", "-cp", classpath, "-d", into.toString(), file.toString()).toArray(new String[0])));
    }
}
