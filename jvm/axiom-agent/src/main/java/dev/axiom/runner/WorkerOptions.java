package dev.axiom.runner;

import java.nio.file.Path;
import java.util.Map;

/** Command-scoped so embedded runCli calls cannot turn on reporting or training in a later run. */
record WorkerOptions(Path xml, Path cache, int prewarm, boolean allowUnmatched) {
    static final WorkerOptions DEFAULT = new WorkerOptions(null, null, 0, false);

    static WorkerOptions parse(Map<String, String> flags, boolean daemon) {
        int prewarm = 0;
        if (flags.containsKey("prewarm")) {
            if (!daemon) throw new IllegalArgumentException("--prewarm is for daemon only");
            try {
                prewarm = Integer.parseInt(flags.get("prewarm"));
                if (prewarm < 1) throw new NumberFormatException();
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--prewarm expects a positive worker count");
            }
        }
        WorkerOptions options = new WorkerOptions(directory(flags, "junit-xml"), directory(flags, "aot-cache"),
                prewarm, !daemon && flags.containsKey("allow-unmatched") && !flags.containsKey("strict-reconcile"));
        if (options.needsForks() && flags.containsKey("in-process")) {
            throw new IllegalArgumentException("Reporting, AOT and prewarming require forked workers. Remove --in-process.");
        }
        return options;
    }

    boolean needsForks() {
        return xml != null || cache != null || prewarm > 0;
    }

    private static Path directory(Map<String, String> flags, String name) {
        String value = flags.get(name);
        if (value == null) return null;
        if (value.isBlank() || value.equals("true")) throw new IllegalArgumentException("--" + name + " needs a directory");
        return Path.of(value).toAbsolutePath().normalize();
    }
}
