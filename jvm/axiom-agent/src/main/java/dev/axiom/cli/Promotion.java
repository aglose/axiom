package dev.axiom.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Inputs shared by the two promotion commands. CI supplies the revision from the capture job.
 *
 * @param pullRequest whether the result serves only later pushes of the same pull request. Then tests may fail or
 *     have no result: they stay selected until they pass. Such a store is never the base of a promotion for main.
 */
public record Promotion(Path repo, Path golden, String target, String revision, Set<String> inventory, boolean pullRequest) {
    static final String PULL_REQUEST_MARKER = "pull-request";

    static String value(Map<String, String> flags, String key) {
        String value = flags.get(key);
        if (value == null || value.isBlank() || value.equals("true")) {
            throw new IllegalArgumentException("Missing value for --" + key);
        }
        return value;
    }

    static Path file(Map<String, String> flags, String key) {
        return Path.of(value(flags, key));
    }

    static Promotion read(Map<String, String> flags) throws IOException {
        String revision = value(flags, "target-revision");
        if (!revision.equals(Files.readString(file(flags, "results-revision")).strip())) {
            throw new IOException("Capture revision differs from target revision");
        }
        boolean pullRequest = flags.containsKey("pull-request");
        Path golden = file(flags, "golden");
        if (pullRequest) return new Promotion(file(flags, "repo"), golden, flags.get("target"), revision, Set.of(), true);
        if (Files.exists(golden.toAbsolutePath().resolveSibling(PULL_REQUEST_MARKER))) {
            throw new IOException(golden + " was recorded on a pull request. Only promote --pull-request may build on it");
        }
        Set<String> inventory = new TreeSet<>();
        for (String id : Files.readAllLines(file(flags, "inventory"))) {
            if (id.isBlank()) continue;
            if (id.contains("\t") || !inventory.add(id)) throw new IOException("Invalid or duplicate test ID " + id);
        }
        if (inventory.isEmpty()) throw new IOException("Empty test inventory");
        return new Promotion(file(flags, "repo"), golden, flags.get("target"), revision, inventory, false);
    }

    public void checkCoverage(Set<String> fresh, Set<String> skipped) throws IOException {
        Set<String> unexpected = new TreeSet<>(fresh);
        unexpected.removeAll(inventory);
        if (!unexpected.isEmpty()) throw new IOException("Results outside inventory: " + unexpected);
        Set<String> missing = new TreeSet<>(inventory);
        missing.removeAll(skipped);
        missing.removeAll(fresh);
        if (!missing.isEmpty()) throw new IOException("Missing fresh results: " + missing);
    }
}
