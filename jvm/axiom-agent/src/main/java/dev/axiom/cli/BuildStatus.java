package dev.axiom.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The stamp the compile build leaves behind ({@code --build-status <file>} of {@code axiom
 * select} and {@code axiom run}), and whether selecting or running on that build is sound.
 *
 * <p>A build that failed part way (a KSP flake, a compile error in one module) leaves the
 * class files of the modules it did not get to as they were: those of the base commit, or of
 * an earlier build. Selection then compares the baseline with stale classes, sees no change
 * where there is one, and skips the very tests that would have caught it. So a stamp that
 * says the build failed, or no stamp at all, refuses the command.
 *
 * <p>The file, written by axiom's build-status init script at the end of the build:
 * <pre>
 * axiom-build-status 1
 * outcome=success|failure
 * failedTask=:path:of:task      (zero or more)
 * finishedAtMs=&lt;epoch millis&gt;
 * gradleVersion=&lt;x&gt;             (informational)
 * </pre>
 * Blank lines and lines starting with {@code #} are skipped, and so are keys this version
 * does not know.
 */
public final class BuildStatus {

    /** Exit code of a command that refused a failed (or unproven) build: 1 is test failures, 2 verify violations. */
    public static final int EXIT_BUILD_NOT_SOUND = 3;

    static final String HEADER = "axiom-build-status";
    static final int VERSION = 1;

    private BuildStatus() {}

    /**
     * What the file says.
     *
     * @param outcome {@code success}, {@code failure}, or whatever else the file had (null if no outcome line)
     * @param finishedAtMs when the build ended, or -1 if the file does not say
     * @param gradleVersion the Gradle version, or null
     */
    public record Stamp(String outcome, List<String> failedTasks, long finishedAtMs, String gradleVersion) {}

    /**
     * The verdict on a stamp.
     *
     * @param proceed whether the command may go on
     * @param message what to print: the ERROR when refused, otherwise a one-line status
     * @param stamp the parsed file, or null if it could not be read or parsed
     * @param blocking the failed tasks, every one of which makes the classes untrustworthy
     */
    public record Decision(boolean proceed, String message, Stamp stamp, List<String> blocking) {}

    /**
     * Parses the lines of a stamp file.
     *
     * @throws IllegalArgumentException if the first line that is not blank or a comment is not
     *     the {@code axiom-build-status 1} header
     */
    public static Stamp parse(List<String> lines) {
        boolean header = false;
        String outcome = null;
        List<String> failed = new ArrayList<>();
        long finishedAt = -1L;
        String gradle = null;
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (!header) {
                String[] parts = line.split("\\s+");
                if (parts.length != 2 || !parts[0].equals(HEADER)) {
                    throw new IllegalArgumentException("it does not start with the line \"" + HEADER + " " + VERSION
                            + "\" (first line: \"" + abbreviate(line) + "\")");
                }
                if (!parts[1].equals(Integer.toString(VERSION))) {
                    throw new IllegalArgumentException("it is format version " + parts[1] + "; this axiom reads version "
                            + VERSION + " (update axiom, or its init scripts, so both are of the same release)");
                }
                header = true;
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).strip();
            String value = line.substring(eq + 1).strip();
            switch (key) {
                case "outcome" -> outcome = value.toLowerCase(Locale.ROOT);
                case "failedTask" -> {
                    if (!value.isEmpty()) failed.add(value);
                }
                case "finishedAtMs" -> {
                    try {
                        finishedAt = Long.parseLong(value);
                    } catch (NumberFormatException e) {
                        finishedAt = -1L;
                    }
                }
                case "gradleVersion" -> gradle = value.isEmpty() ? null : value;
                default -> {
                    // written by a newer init script
                }
            }
        }
        if (!header) throw new IllegalArgumentException("it is empty");
        return new Stamp(outcome, List.copyOf(failed), finishedAt, gradle);
    }

    /** {@link #decide(List, String, long)} for a file; a file that cannot be read is refused. */
    public static Decision decide(Path file, long nowMs) {
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            lines = null;
        }
        return decide(lines, String.valueOf(file), nowMs);
    }

    /**
     * Whether a command may use the classes of the build the stamp describes.
     *
     * <ul>
     *   <li>No stamp ({@code lines == null}), or one that does not parse: refused. Nothing
     *       proves the build finished.</li>
     *   <li>{@code outcome=success} with no failed task: go on.</li>
     *   <li>Any failed task, any other outcome, or a failure that names no task
     *       (configuration failed): refused.</li>
     * </ul>
     *
     * <p>A failed test task is refused too. It does not make the classes it tested stale, but
     * without {@code --continue} Gradle starts no task after the first failure, so modules
     * later in the build may never have been compiled. The stamp cannot say whether the build
     * ran with {@code --continue}: the start parameter is part of the configuration that the
     * configuration cache reuses, so a value recorded once would be repeated by later builds
     * that ran without it. Write the stamp from a compile-only Gradle invocation.
     */
    public static Decision decide(List<String> lines, String source, long nowMs) {
        if (lines == null) {
            return refuse(null, List.of(), "the build status file " + source + " does not exist or cannot be read."
                    + " Nothing shows that the build which compiled these classes finished.");
        }
        Stamp stamp;
        try {
            stamp = parse(lines);
        } catch (IllegalArgumentException e) {
            return refuse(null, List.of(), "the build status file " + source + " is not one axiom can read: " + e.getMessage() + ".");
        }
        List<String> blocking = stamp.failedTasks();
        String age = describeAge(stamp, nowMs);
        if ("failure".equals(stamp.outcome()) && stamp.failedTasks().isEmpty()) {
            return refuse(stamp, List.of(), "the build failed (" + age + ") without naming a failed task,"
                    + " for example while it was configured.");
        }
        if (!"success".equals(stamp.outcome()) && !"failure".equals(stamp.outcome())) {
            return refuse(stamp, List.of(), "the build status file " + source + " has "
                    + (stamp.outcome() == null ? "no outcome line" : "the unknown outcome \"" + stamp.outcome() + "\"") + ".");
        }
        if (!blocking.isEmpty()) {
            return new Decision(false, refusal("the build FAILED (" + age + ") in " + blocking.size() + " task(s): "
                    + sample(blocking) + ". The modules the build did not get to still have the class files of an"
                    + " earlier build. (If that build also ran tests, write the stamp from a compile-only Gradle"
                    + " invocation instead.)"), stamp, List.copyOf(blocking));
        }
        String gradle = stamp.gradleVersion() == null ? "" : ", Gradle " + stamp.gradleVersion();
        return new Decision(true, "[axiom] Build status: success (" + age + gradle + ")", stamp, List.of());
    }

    private static Decision refuse(Stamp stamp, List<String> blocking, String why) {
        return new Decision(false, refusal(why), stamp, blocking);
    }

    private static String refusal(String why) {
        return "[axiom] ERROR: " + why + "\n"
                + "[axiom] Selecting or running tests on the classes of a build that did not succeed is unsound:"
                + " a module that was not compiled shows no change, and the tests that would catch the change are"
                + " skipped. Fix or retry the build (a KSP or kapt flake usually passes on a retry), then run axiom"
                + " again. Exit code " + EXIT_BUILD_NOT_SOUND + ".";
    }

    /** "finished 42 s ago" and the like; a stamp much older than the run gets a warning in the text. */
    static String describeAge(Stamp stamp, long nowMs) {
        if (stamp.finishedAtMs() <= 0L) return "finish time unknown";
        long ageMs = nowMs - stamp.finishedAtMs();
        if (ageMs < -60_000L) return "finished in the future by the clock here, " + (-ageMs / 1000L) + " s ahead";
        long s = Math.max(0L, ageMs / 1000L);
        String age = s < 120L ? s + " s" : s < 7200L ? (s / 60L) + " min" : (s / 3600L) + " h";
        String text = "finished " + age + " ago";
        // A stamp left over from an earlier build says nothing about this one
        if (s > 6L * 3600L) text += "; WARNING: that is old, make sure the build of this commit wrote it";
        return text;
    }

    private static String sample(List<String> tasks) {
        if (tasks.size() <= 10) return String.join(", ", tasks);
        return String.join(", ", tasks.subList(0, 10)) + " (+" + (tasks.size() - 10) + " more)";
    }

    private static String abbreviate(String s) {
        return s.length() <= 60 ? s : s.substring(0, 57) + "...";
    }
}
