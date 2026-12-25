package dev.axiom.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Attribute a selected ID once, even when several reasons or tasks overlap. No raw lookup paths. */
final class SelectionCosts {
    private record Group(String task, String reason) {}
    private static final class Cost { long count, duration; }

    static boolean external(String reason) {
        return reason.contains("FILE") || reason.contains("DIRECTORY") || reason.contains("EXTERNAL")
                || reason.contains("LOOKUP") || reason.contains("ENVIRONMENT");
    }

    static void write(Path output, AxiomMain.SelectionResult selection, AxiomMain.GoldenStore store,
                      Map<String, String> taskNames, Set<String> heavy) throws IOException {
        Map<Group, Cost> totals = new HashMap<>();
        for (String id : selection.toRun()) {
            var rec = store.tests().get(id);
            var reasons = selection.reasons().getOrDefault(id, List.of());
            Set<String> tasks = new TreeSet<>();
            if (rec != null) {
                for (String atom : rec.atoms()) {
                    if (!atom.startsWith("TASK:")) continue;
                    String task = taskNames.get(atom);
                    tasks.add(task != null && task.matches(":[A-Za-z0-9_:.-]+") ? task : "(unknown)");
                }
            }
            String capture = store.atoms().get("DIAG|" + id);
            boolean jar = reasons.stream().map(selection.taskChanges()::get).filter(Objects::nonNull)
                    .flatMap(detail -> detail.changes().stream()).anyMatch(c -> c.category().name().contains("JAR"));
            String label = reasons.contains("PREVIOUSLY_FAILED") ? "previous-failure"
                    : heavy.contains(id) ? "archunit"
                    : rec == null ? "discovery"
                    : jar ? "jar-change"
                    : reasons.stream().anyMatch(SelectionCosts::external) ? "external-state"
                    : Set.of("parallel-jupiter", "external-state", "cumulative-capture").contains(
                            Objects.toString(capture, "")) ? capture
                    : reasons.contains("UNSEALED") ? "unsealed"
                    : reasons.contains("EMPTY_WITNESS") ? "empty-witness"
                    : reasons.stream().anyMatch(r -> r.startsWith("TASK")) ? "task-change" : "code-change";
            Group group = new Group(tasks.isEmpty() ? "(unattributed)" : String.join(",", tasks), label);
            Cost cost = totals.computeIfAbsent(group, ignored -> new Cost());
            cost.count++;
            if (rec != null) cost.duration += rec.durationUs();
        }
        var groups = new ArrayList<>(totals.keySet());
        groups.sort(Comparator.<Group>comparingLong(g -> totals.get(g).duration).reversed()
                .thenComparing(Group::task).thenComparing(Group::reason));
        List<String> lines = new ArrayList<>(List.of("tasks\treason\tselected\thistorical_us"));
        for (Group group : groups) {
            Cost c = totals.get(group);
            lines.add(group.task + "\t" + group.reason + "\t" + c.count + "\t" + c.duration);
        }
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.write(output, lines);
    }
}
