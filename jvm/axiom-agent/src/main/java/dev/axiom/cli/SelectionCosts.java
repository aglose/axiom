package dev.axiom.cli;

import dev.axiom.hash.DynamicAtoms;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Attribute a selected ID once, even when several reasons or tasks overlap. No raw lookup paths. */
final class SelectionCosts {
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

    static void write(Path output, AxiomMain.SelectionResult selection, AxiomMain.GoldenStore store,
                      Map<String, String> taskNames, Set<String> heavy) throws IOException {
        Map<Group, Cost> totals = new HashMap<>();
        for (String id : selection.toRun()) {
            var rec = store.tests().get(id);
            Set<String> tasks = new TreeSet<>();
            if (rec != null) {
                for (String atom : rec.atoms()) {
                    if (!atom.startsWith("TASK:")) continue;
                    String task = taskNames.get(atom);
                    tasks.add(task != null && task.matches(":[A-Za-z0-9_:.-]+") ? task : "(unknown)");
                }
            }
            String label = label(selection.reasons().getOrDefault(id, List.of()), selection);
            Group group = new Group(tasks.isEmpty() ? "(unattributed)" : String.join(",", tasks), label,
                    heavy.contains(id) ? "heavy" : "fast");
            Cost cost = totals.computeIfAbsent(group, ignored -> new Cost());
            cost.count++;
            if (rec != null) cost.duration += rec.durationUs();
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
