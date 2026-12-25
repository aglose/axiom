package dev.axiom.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What only kotlin-reflect sees: the annotations of a property, and what the metadata says of its type. */
class KotlinDeclarationsTest {
    private static final String SOURCE = """
            package fixture
            annotation class Limit(val value: Int)
            class RateTable(@property:Limit(1) val rate: Int, private val unit: List<String>) {
                fun total() = rate + unit.size
            }
            """;

    @ParameterizedTest
    @CsvSource({"Limit(1),Limit(2),true", "List<String>,List<String?>,true", "rate + unit,/* same */ rate + unit,false",
            "rate + unit,2 * rate + unit,false"})
    void theClassHashFollowsWhatReflectionSees(String before, String after, boolean changes, @TempDir Path root) throws Exception {
        assertEquals(changes, !header(root.resolve("a"), SOURCE).equals(header(root.resolve("b"), SOURCE.replace(before, after))));
    }

    private static String header(Path dir, String source) throws Exception {
        Path file = Files.writeString(Files.createDirectories(dir).resolve("RateTable.kt"), source);
        KotlinTestCompiler.compile(file, dir.resolve("out"));
        Map<String, String> atoms = new TreeMap<>();
        AxiomCanonicalHasher.hashClassBytes(Files.readAllBytes(dir.resolve("out/fixture/RateTable.class")), atoms);
        return atoms.get("H:fixture/RateTable");
    }
}
