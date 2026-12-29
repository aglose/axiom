package dev.axiom.cli;

import dev.axiom.hash.DynamicAtoms;
import dev.axiom.hash.TaskEnvironments;
import dev.axiom.store.AxiomBinaryStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Attribute a selected ID once, even when several reasons or tasks overlap. No raw lookup paths. */
final class SelectionCosts {
    record History(long durationUs, List<String> taskAtoms) {
        static final History NEW = new History(0, List.of());
    }

    /** Keep just the selected tests' history before releasing the baseline. Only reasons need task postings. */
    static Map<String, History> history(Set<String> selected, AxiomMain.GoldenStore golden,
                                        AxiomBinaryStore.IndexedStore indexed, boolean includeTasks) {
        Map<String, History> history = new HashMap<>();
        if (selected.isEmpty()) return history;
        if (indexed == null) {
            for (String id : selected) {
                var rec = golden.tests().get(id);
                if (rec == null) {
                    history.put(id, History.NEW);
                } else {
                    List<String> tasks = includeTasks
                            ? rec.atoms().stream().filter(TaskEnvironments::isTaskAtom).toList() : List.of();
                    history.put(id, new History(rec.durationUs(), tasks));
                }
            }
            return history;
        }

        for (String id : selected) history.put(id, History.NEW);
        Map<Integer, List<String>> tasks = new HashMap<>();
        if (includeTasks) {
            int[] range = indexed.prefixRange(TaskEnvironments.TASK_PREFIX);
            for (int a = range[0]; a < range[1]; a++) {
                for (int t : indexed.invertedIndex[a]) {
                    if (history.containsKey(indexed.testIds[t])) {
                        tasks.computeIfAbsent(t, ignored -> new ArrayList<>(1)).add(indexed.atomKeys[a]);
                    }
                }
            }
        }
        // Test IDs need not be sorted. As in toGoldenStore(), the last record for an ID wins.
        for (int t = 0; t < indexed.testIds.length; t++) {
            String id = indexed.testIds[t];
            if (history.containsKey(id)) {
                history.put(id, new History(indexed.testDurationUs[t], tasks.getOrDefault(t, List.of())));
            }
        }
        return history;
    }

    private record Group(String task, String reason, String lane) {}
    private static final class Cost { long count, duration; }

    /** What the change did first. The reasons at the end hold for a test without any change. */
    private static String label(List<String> reasons, AxiomMain.SelectionResult selection) {
        boolean code = false, input = false, task = false, jar = false, discovery = false;
        for (String r : reasons) {
            if (r.startsWith("NEW_") || r.startsWith("MODIFIED_UNWITNESSED")) {
                discovery = true;
            } else if (r.startsWith("TASK:")) {
                var detail = selection.taskChanges().get(r);
                if (detail != null && detail.changes().stream().anyMatch(c -> c.category().name().contains("JAR"))) jar = true;
                else task = true;
            } else if (DynamicAtoms.isDynamic(r)) {
                input = true;
            } else if (r.indexOf(':') > 0) {
                code = true;
            }
        }
        return code ? "code-change" : input ? "file-or-resource-change" : jar ? "jar-change" : task ? "task-change"
                : discovery ? "discovery"
                : reasons.contains("PREVIOUSLY_FAILED") ? "previous-failure"
                : reasons.contains("EMPTY_WITNESS") ? "empty-witness" : "unsealed";
    }

    static void write(Path output, AxiomMain.SelectionResult selection, Map<String, History> history,
                      Map<String, String> taskNames, Set<String> heavy) throws IOException {
        Map<Group, Cost> totals = new HashMap<>();
        for (String id : selection.toRun()) {
            var rec = history.get(id);
            Set<String> tasks = new TreeSet<>();
            for (String atom : rec.taskAtoms()) {
                String task = taskNames.get(atom);
                tasks.add(task != null && task.matches(":[A-Za-z0-9_:.-]+") ? task : "(unknown)");
            }
            String label = label(selection.reasons().getOrDefault(id, List.of()), selection);
            Group group = new Group(tasks.isEmpty() ? "(unattributed)" : String.join(",", tasks), label,
                    heavy.contains(id) ? "heavy" : "fast");
            Cost cost = totals.computeIfAbsent(group, ignored -> new Cost());
            cost.count++;
            cost.duration += rec.durationUs();
        }
        var groups = new ArrayList<>(totals.keySet());
        groups.sort(Comparator.<Group>comparingLong(g -> totals.get(g).duration).reversed()
                .thenComparing(Group::task).thenComparing(Group::reason).thenComparing(Group::lane));
        List<String> lines = new ArrayList<>(List.of("tasks\treason\tlane\tselected\thistorical_us"));
        for (Group group : groups) {
            Cost c = totals.get(group);
            lines.add(group.task + "\t" + group.reason + "\t" + group.lane + "\t" + c.count + "\t" + c.duration);
        }
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.write(output, lines);
    }
}
