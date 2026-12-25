package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SelectionCostsTest {
    @Test void reportsWhatSelectedATestOnceWithNoPrivateLookupDetails(@TempDir Path dir) throws Exception {
        var reasons = new LinkedHashMap<String, List<String>>();
        reasons.put("A#t", List.of("H:A", "UNSEALED"));
        reasons.put("B#t", List.of("FILE:/private/path"));
        reasons.put("C#t", List.of("TASK:a", "PREVIOUSLY_FAILED"));
        reasons.put("D#t", List.of("M:D#t()V"));
        reasons.put("E#t", List.of("UNSEALED"));
        reasons.put("F#t", List.of("NEW_TASK_MEMBER:TASK:a"));
        Map<String,AxiomMain.WitnessRecord> tests = new TreeMap<>();
        for (String id : reasons.keySet()) tests.put(id, new AxiomMain.WitnessRecord(id, true, true,
                1 + tests.size(), List.of("H:A","TASK:a", "TASK:b")));
        var selected = new AxiomMain.SelectionResult(Set.of(), reasons.keySet(), Set.of(), reasons, 6);
        Path out = dir.resolve("cost.tsv");
        SelectionCosts.write(out, selected, new AxiomMain.GoldenStore(Map.of(), tests),
                Map.of("TASK:a",":a:test","TASK:b",":b:test"), Set.of("D#t"));
        assertEquals(List.of("tasks\treason\tlane\tselected\thistorical_us",
                ":a:test,:b:test\tdiscovery\tfast\t1\t6",
                ":a:test,:b:test\tunsealed\tfast\t1\t5",
                ":a:test,:b:test\tcode-change\theavy\t1\t4",
                ":a:test,:b:test\ttask-change\tfast\t1\t3",
                ":a:test,:b:test\tfile-or-resource-change\tfast\t1\t2",
                ":a:test,:b:test\tcode-change\tfast\t1\t1"), Files.readAllLines(out));
    }
}
