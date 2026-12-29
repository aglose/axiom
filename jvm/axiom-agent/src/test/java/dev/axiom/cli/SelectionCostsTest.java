package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.*;
import dev.axiom.store.AxiomBinaryStore;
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
        var history = SelectionCosts.history(selected.toRun(), new AxiomMain.GoldenStore(Map.of(), tests), null, true);
        SelectionCosts.write(out, selected, history,
                Map.of("TASK:a",":a:test","TASK:b",":b:test"), Set.of("D#t"));
        assertEquals(List.of("tasks\treason\tlane\tselected\thistorical_us",
                ":a:test,:b:test\tdiscovery\tfast\t1\t6",
                ":a:test,:b:test\tunsealed\tfast\t1\t5",
                ":a:test,:b:test\tcode-change\theavy\t1\t4",
                ":a:test,:b:test\ttask-change\tfast\t1\t3",
                ":a:test,:b:test\tfile-or-resource-change\tfast\t1\t2",
                ":a:test,:b:test\tcode-change\tfast\t1\t1"), Files.readAllLines(out));
    }

    @Test void indexedHistoryUsesOnlySelectedTaskPostingsAndTheLastRecordOfEachId(@TempDir Path dir) throws Exception {
        Map<String, AxiomMain.WitnessRecord> tests = new LinkedHashMap<>();
        tests.put("first", new AxiomMain.WitnessRecord("Rate#price", true, true, 3, List.of("TASK:old")));
        tests.put("second", new AxiomMain.WitnessRecord("Tax#rate", true, true, 5, List.of("TASK:skip")));
        tests.put("last", new AxiomMain.WitnessRecord("Rate#price", true, true, 8,
                List.of("H:Rate", "TASK:a", "TASK:b", "TASK_RES:a")));
        Path file = dir.resolve("golden.axb");
        // Task atoms that have no hash still attribute a test to a task.
        AxiomBinaryStore.writeBinary(file, new AxiomMain.GoldenStore(Map.of("H:Rate", "abc"), tests));
        var indexed = AxiomBinaryStore.readIndexed(file);
        Set<String> selected = Set.of("Rate#price", "Fee#added");
        assertEquals(Map.of("Rate#price", new SelectionCosts.History(8, List.of("TASK:a", "TASK:b")),
                        "Fee#added", new SelectionCosts.History(0, List.of())),
                SelectionCosts.history(selected, null, indexed, true));
        assertEquals(Map.of("Rate#price", new SelectionCosts.History(8, List.of()),
                        "Fee#added", new SelectionCosts.History(0, List.of())),
                SelectionCosts.history(selected, null, indexed, false));
    }

    @Test void selectReportsTheSameDurationsAndReasonsForTextAndBinary(@TempDir Path dir) throws Exception {
        Path repo = Files.createDirectory(dir.resolve("repo"));
        Path text = Files.writeString(dir.resolve("golden.axg"), """
                #AXIOM-GOLDEN-V4 0 3
                T	Rate#price	0	1	42	H:Rate,TASK:a,TASK:b
                T	Fee#tax	1	0	11	H:Fee
                T	Tax#skip	1	1	27	H:Tax
                """);
        Path binary = dir.resolve("golden.axb");
        AxiomBinaryStore.writeBinary(binary, AxiomMain.readGolden(text));
        for (Path baseline : List.of(text, binary)) {
            Path reasons = dir.resolve(baseline.getFileName() + ".reasons");
            Path durations = dir.resolve(baseline.getFileName() + ".durations");
            assertEquals(0, AxiomMain.runCli("select", "--repo", repo.toString(), "--golden", baseline.toString(),
                    "--durations-out", durations.toString(), "--reasons-out", reasons.toString()));
            assertEquals(List.of("Fee#tax	11", "Rate#price	42"), Files.readAllLines(durations));
            assertEquals(List.of("tasks	reason	lane	selected	historical_us",
                    "(unknown)	previous-failure	fast	1	42",
                    "(unattributed)	unsealed	fast	1	11"), Files.readAllLines(reasons));
        }
    }
}
