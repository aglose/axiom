package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SelectionCostsTest {
    @Test void reportsExactlyOnceWithNoPrivateLookupDetails(@TempDir Path dir) throws Exception {
        var ids = List.of("A#t", "B#t", "C#t", "D#t", "E#t");
        Map<String,AxiomMain.WitnessRecord> tests = new TreeMap<>();
        for (String id : ids) tests.put(id, new AxiomMain.WitnessRecord(id, true, true,
                1 + ids.indexOf(id), List.of("H:A","TASK:a", "TASK:b")));
        var store = new AxiomMain.GoldenStore(Map.of("DIAG|B#t","parallel-jupiter",
                "DIAG|C#t","cumulative-capture"), tests);
        var selected = new AxiomMain.SelectionResult(Set.of(), Set.copyOf(ids), Set.of(),
                Map.of("A#t", List.of("FILE:/private/path", "H:A")), 5);
        Path out = dir.resolve("cost.tsv");
        SelectionCosts.write(out, selected, store, Map.of("TASK:a",":a:test","TASK:b",":b:test"), Set.of("D#t"));
        String text = Files.readString(out);
        for (String reason : List.of("archunit","external-state","cumulative-capture","parallel-jupiter","code-change")) {
            assertTrue(text.contains(reason));
        }
        assertFalse(text.contains("/private"));
        var rows = Files.readAllLines(out).stream().skip(1).map(s -> s.split("\t")).toList();
        assertEquals(5, rows.stream().mapToInt(r -> Integer.parseInt(r[2])).sum());
        assertEquals(15, rows.stream().mapToLong(r -> Long.parseLong(r[3])).sum());
        assertEquals("5", rows.get(0)[3]);
    }
}
