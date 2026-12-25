package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.axiom.runner.AxiomRunner;
import dev.axiom.runner.InheritedNested;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which test classes run a {@code @Nested} class, and what a change to that selects. */
class NestedHostsTest {
    private static final String JUPITER = Path.of(Test.class.getProtectionDomain().getCodeSource().getLocation().getPath()).toString();
    private static final String REMOTE = "library.Contract$Remote#remote";

    @TempDir Path temp;
    private Path repo;
    private Path shop;
    private Path stock;
    private Path library;
    /** The classes of shop as other tasks see them: on the class path, but not among the classes they run. */
    private Path shared;
    private Path manifest;

    @BeforeEach void twoTestTasksAndALibraryOutsideTheRepository() throws Exception {
        repo = temp.resolve("repo");
        shop = Files.createDirectories(repo.resolve("shop/build/classes/java/test"));
        stock = Files.createDirectories(repo.resolve("stock/build/classes/java/test"));
        library = Files.createDirectories(temp.resolve("library"));
        shared = Files.createSymbolicLink(temp.resolve("shared"), shop);
        compile(library, "library.Contract", "public abstract class Contract { @Nested public class Remote { @Test void remote() {} } }");
        compile(library, "library.Middle", "public abstract class Middle extends Contract {}");
        manifest = temp.resolve("classpaths.tsv");
        Files.writeString(manifest, row("shop", shop) + row("stock", stock));
    }

    private String row(String module, Path classes) {
        return ":" + module + "\ttest\t" + repo.resolve(module) + "\t"
                + String.join(File.pathSeparator, classes.toString(), shared.toString(), library.toString(), JUPITER) + "\t\t\n";
    }

    @Test void aNestedClassRunsInTheClassThatContainsItAndInTheOnesThatInheritIt() throws Exception {
        compile(shop, "prices.PriceTest", "class PriceTest { @Nested class Plain { @Test void t() {} } static class Rows {} }");
        compile(shop, "prices.Base", "public abstract class Base { @Nested class Shared { @Nested class Deep {} } }");
        compile(shop, "prices.Unused", "abstract class Unused { @Nested class Shared {} }");
        compile(shop, "prices.Middle", "abstract class Middle extends Base {}");
        compile(shop, "prices.FeeTest", "class FeeTest extends Middle { static class RowTest extends Base {} }");
        // Local reaches the nested classes of Base, and FeesTest gets Local from a superclass
        compile(shop, "prices.LocalTest", "class LocalTest { @Nested class Local extends Middle {} }");
        compile(shop, "prices.FeesTest", "final class FeesTest extends LocalTest {}");
        // Base is on the class path of the other task, in another package
        compile(stock, "stock.StockTest", "class StockTest extends prices.Base {}");
        // Another class of the same name in the other task has nothing to do with it
        compile(stock, "prices.PriceTest", "class PriceTest {}");
        compile(shop, "prices.TaxTest", "class TaxTest extends library.Middle {}");

        assertEquals(Map.of(":shop", Map.of("prices.PriceTest", false)), hosts("prices.PriceTest$Plain"));
        assertNull(hosts("prices.PriceTest$Rows"));
        assertNull(hosts("prices.PriceTest$Gone"));
        Map<String, Map<String, Boolean>> shared = Map.of(
                ":shop", Map.of("prices.FeeTest", true, "prices.FeeTest$RowTest", true, "prices.LocalTest", true, "prices.FeesTest", true),
                ":stock", Map.of("stock.StockTest", true));
        assertEquals(shared, hosts("prices.Base$Shared"));
        assertEquals(shared, hosts("prices.Base$Shared$Deep"));
        assertEquals(Map.of(":shop", Map.of("prices.LocalTest", false, "prices.FeesTest", true)), hosts("prices.LocalTest$Local"));
        assertEquals(Map.of(), hosts("prices.Unused$Shared"));
        assertEquals(Map.of(":shop", Map.of("prices.TaxTest", true)), hosts("library.Contract$Remote"));
        assertNull(hosts("library.Contract$Gone"));
    }

    @Test void whatIsBetweenATestClassAndTheNestedClassCanBeAnywhereOnTheClassPath() throws Exception {
        compile(shop, "prices.Base", "public abstract class Base { @Nested public class Shared {} }");
        compile(shop, "prices.Hidden", "abstract class Hidden { @Nested class Shared {} }");
        compile(library, "kit.Kit", "public abstract class Kit extends prices.Base {}");
        compile(library, "kit.KitTest", "public abstract class KitTest { @Nested public class Local extends Kit {} }");
        // Only classes of its own package can extend a class that is not public, but not only test classes
        compile(library, "prices.Seen", "public abstract class Seen extends Hidden {}");
        compile(stock, "stock.StockTest", "class StockTest extends kit.Kit {}");
        compile(stock, "stock.LocalTest", "class LocalTest extends kit.KitTest {}");
        compile(stock, "stock.SeenTest", "class SeenTest extends prices.Seen {}");

        assertEquals(Map.of(":stock", Map.of("stock.StockTest", true, "stock.LocalTest", true)), hosts("prices.Base$Shared"));
        assertEquals(Map.of(":stock", Map.of("stock.LocalTest", true)), hosts("kit.KitTest$Local"));
        assertEquals(Map.of(":stock", Map.of("stock.SeenTest", true)), hosts("prices.Hidden$Shared"));
        compile(shop, "prices.BaseTest", "final class BaseTest extends Base { @Nested class Own {} }");
        assertEquals(Map.of(":shop", Map.of("prices.BaseTest", true), ":stock", Map.of("stock.StockTest", true, "stock.LocalTest", true)),
                hosts("prices.Base$Shared"));
        assertEquals(Map.of(":shop", Map.of("prices.BaseTest", false)), hosts("prices.BaseTest$Own"));
    }

    @Test void aClassThatStartsToInheritFromALibrarySelectsTestsNobodyRecorded() throws Exception {
        compile(shop, "prices.FeeTest", "class FeeTest { @Test void fee() {} }");
        compile(stock, "stock.StockTest", "class StockTest { @Test void stock() {} }");
        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, Files.createDirectories(temp.resolve("witness")), golden, null, null, true, manifest);
        assertEquals(Set.of(), select(golden));

        compile(shop, "prices.FeeTest", "class FeeTest extends library.Middle { @Test void fee() {} }");
        assertEquals(Set.of(":shop\t" + REMOTE, "#helper\t:shop\t" + REMOTE, ":shop\tprices.FeeTest", "#helper\t:shop\tprices.FeeTest"),
                select(golden).stream().filter(l -> !l.contains("#fee")).collect(java.util.stream.Collectors.toSet()));

        // The condition is not met while recording, and nothing says whether it is now
        compile(shop, "prices.FeeTest", "@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = \"FEES\", matches = \"on\")"
                + " class FeeTest extends library.Middle { @Test void fee() {} }");
        AxiomMain.runSnapshot(repo, temp.resolve("witness"), golden, null, null, true, manifest);
        assertEquals(true, select(golden).contains(":shop\t" + REMOTE));
    }

    private Set<String> select(Path golden) throws Exception {
        Path filter = temp.resolve("filter");
        assertEquals(0, AxiomMain.runCli("select", "--repo", repo.toString(), "--golden", golden.toString(),
                "--manifest", manifest.toString(), "--gradle-filter-out", filter.toString()));
        return new TreeSet<>(Files.readAllLines(filter));
    }

    private Map<String, Map<String, Boolean>> hosts(String nested) throws Exception {
        var rows = AxiomRunner.readManifest(manifest);
        return new InheritedNested(AxiomRunner.indexTestClassRows(rows), rows).hostsOf(nested);
    }

    private void compile(Path into, String name, String source) throws Exception {
        int dot = name.lastIndexOf('.');
        Path file = Files.writeString(Files.createDirectories(temp.resolve("src")).resolve(name.substring(dot + 1) + ".java"),
                "package " + name.substring(0, dot) + "; import org.junit.jupiter.api.*;\n" + source);
        String classpath = String.join(File.pathSeparator, into.toString(), shop.toString(), library.toString(), JUPITER);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                List.of("-proc:none", "-nowarn", "-cp", classpath, "-d", into.toString(), file.toString()).toArray(new String[0])));
    }
}
