package dev.axiom.cli;

import static java.nio.charset.StandardCharsets.UTF_8;

import dev.axiom.runner.AxiomRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Results observed by Gradle, independently of the worker agent. Reconcile before merging retries,
 * parameterized invocations or tasks. A missing witness must not disappear from both sides of verify.
 * Non-Gradle capture sources (and older directories) have no Gradle ledger.
 */
final class CaptureInventory {
    private record Execution(String id, boolean passed) {}
    private final Map<Execution, Integer> outstanding = new HashMap<>();
    private final Path file;
    private String directory, task;

    private CaptureInventory(Path file) {
        this.file = file;
    }

    static void checkTasks(Path root, Map<String, AxiomRunner.ModuleClasspath> rows) throws IOException {
        if (rows.isEmpty() || !Files.isDirectory(root)) return;
        var seen = new HashSet<String>();
        try (var files = Files.walk(root)) {
            for (Path path : files.filter(f -> f.toString().endsWith(".jsonl.expected")).toList()) {
                String[] fields = Files.readString(path).split("\t", -1);
                if (fields.length != 2) throw new IOException("Invalid task expectation in " + path);
                seen.add(new CaptureInventory(path).decode(fields[1]));
            }
        }
        if (seen.isEmpty()) return; // captures from sources other than the shadow init script
        for (var row : rows.values()) {
            if (row.moduleDir() == null || !seen.contains(row.moduleDir().toAbsolutePath() + "\n" + row.taskName())) {
                throw new IOException("Missing Gradle task from capture: " + row.taskPath()
                        + ". Export only the captured suite with -Daxiom.export.tasks.");
            }
        }
    }

    static void checkDirectory(Path root) throws IOException {
        try (var files = Files.walk(root)) {
            for (Path path : files.filter(Files::isRegularFile).toList()) {
                String name = path.getFileName().toString();
                if (name.endsWith(".jsonl.expected")) {
                    String state = Files.readString(path).split("\t", -1)[0];
                    if (state.equals("NO-SOURCE") || state.equals("EXCLUDED")) continue;
                    if (!state.equals("EXPECTED")) throw new IOException("Invalid task expectation in " + path);
                    Path result = path.resolveSibling(name.substring(0, name.length() - ".expected".length()) + ".gradle");
                    if (!Files.isRegularFile(result)) throw new IOException("Missing Gradle results: " + result);
                } else if (name.endsWith(".jsonl.gradle")) {
                    Path witness = path.resolveSibling(name.substring(0, name.length() - ".gradle".length()));
                    if (!Files.isRegularFile(witness)) throw new IOException("Missing Axiom witnesses: " + witness);
                }
            }
        }
    }

    static CaptureInventory open(Path witness) throws IOException {
        var inventory = new CaptureInventory(Path.of(witness + ".gradle"));
        Path expected = Path.of(witness + ".expected");
        if (Files.exists(inventory.file)) {
            inventory.read();
            if (!Files.isRegularFile(expected)) throw inventory.invalid("missing task expectation");
            String[] fields = Files.readString(expected).split("\t", -1);
            if (fields.length != 2 || !fields[0].equals("EXPECTED")
                    || !inventory.decode(fields[1]).equals(inventory.directory + "\n" + inventory.task)) {
                throw inventory.invalid("Gradle results belong to another task");
            }
        } else if (Files.exists(expected)) {
            throw inventory.invalid("missing Gradle ledger");
        }
        return inventory;
    }

    private IOException invalid(String reason) {
        return new IOException("Incomplete Gradle capture in " + file + ": " + reason);
    }

    private String decode(String text) throws IOException {
        try {
            return new String(Base64.getUrlDecoder().decode(text), UTF_8);
        } catch (IllegalArgumentException e) {
            throw invalid("invalid encoded identity");
        }
    }

    private void read() throws IOException {
        try (var reader = Files.newBufferedReader(file, UTF_8)) {
            String first = reader.readLine();
            String[] header = first == null ? new String[0] : first.split("\t", -1);
            if (header.length != 3 || !header[0].equals("AXIOM1")) throw invalid("invalid header");
            directory = decode(header[1]);
            task = decode(header[2]);
            int count = 0;
            for (String line; (line = reader.readLine()) != null;) {
                String[] row = line.split("\t", -1);
                if (row.length != 2) throw invalid("invalid result");
                if (row[0].equals("END")) {
                    if (!Integer.toString(count).equals(row[1]) || reader.readLine() != null) {
                        throw invalid("result count mismatch");
                    }
                    return;
                }
                count++;
                String id = decode(row[1]);
                switch (row[0]) {
                    case "SUCCESS", "FAILURE" -> outstanding.merge(
                            new Execution(canonical(id), row[0].equals("SUCCESS")), 1, Integer::sum);
                    case "SKIPPED" -> { /* Disabled tests need no witness. */ }
                    default -> throw invalid("unexpected result " + row[0] + " for " + id);
                }
            }
            throw invalid("missing end of Gradle results");
        }
    }

    // Platform reports foo(), foo(String)[1], etc. The listener records a MethodSource without
    // arguments. Keep JUnit 4 bracket suffixes intact and count every invocation independently.
    private static final Pattern ARGUMENTS = Pattern.compile("\\([^()]*\\)(?:\\[\\d+])?$");

    private static String canonical(String id) {
        return ARGUMENTS.matcher(id).replaceFirst("");
    }

    void record(Map<String, Object> obj, boolean requireCurrent) throws IOException {
        if (task == null) {
            if (requireCurrent && obj.get("capture_v") instanceof Number version && version.intValue() >= 3
                    && (obj.get("task_name") != null || obj.get("task_dir") != null)) {
                throw invalid("missing Gradle ledger. Recapture with the current shadow init script");
            }
            return;
        }
        if (!directory.equals(obj.get("task_dir")) || !task.equals(obj.get("task_name"))) {
            throw invalid("witness belongs to another task: " + obj.get("test"));
        }
        if (!(obj.get("test") instanceof String id) || !(obj.get("passed") instanceof Boolean passed)) {
            throw invalid("missing test ID or outcome");
        }
        Execution key = new Execution(canonical(id), passed);
        Integer count = outstanding.get(key);
        if (count == null) throw invalid("unmatched witness or outcome for " + id);
        if (count == 1) outstanding.remove(key);
        else outstanding.put(key, count - 1);
    }

    void finish() throws IOException {
        if (!outstanding.isEmpty()) throw invalid("missing witness for " + outstanding.keySet().iterator().next());
    }
}
