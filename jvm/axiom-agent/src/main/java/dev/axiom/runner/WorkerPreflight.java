package dev.axiom.runner;

import dev.axiom.runner.AxiomRunner.ModuleClasspath;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** Check the whole selection before any test starts. Never substitute the coordinator JDK for a broken toolchain. */
final class WorkerPreflight {
    private WorkerPreflight() {}

    static void check(ModuleClasspath row, String java, List<String> extra) throws IOException {
        Path cwd = row.workingDir();
        if (cwd != null && (!Files.isDirectory(cwd) || !Files.isExecutable(cwd))) {
            throw bad(row, "working directory is unavailable: " + cwd);
        }
        Path binary = Path.of(java);
        if (!Files.isRegularFile(binary) || !Files.isExecutable(binary)) {
            throw bad(row, "Java executable is unavailable: " + binary);
        }
        int version = WorkerLauncher.javaFeatureVersion(binary);
        if (version < 17) throw bad(row, "worker needs Java 17 or newer, found "
                + (version < 0 ? "an unrecognized JDK" : "Java " + version) + " at " + java);
        AxiomRunner.Launch launch = row.launch();
        if (launch.javaRelease() != null) {
            byte[] bytes = Files.readAllBytes(binary.toRealPath().getParent().getParent().resolve("release"));
            String digest = HexFormat.of().formatHex(WorkerKey.sha256().digest(bytes), 0, 16);
            if (!digest.equals(launch.javaRelease())) throw bad(row, "JDK release changed since export");
        }
        if (launch.envOverridesHash() != null && !launch.envOverridesHash().isBlank()
                && (row.envOverrides() == null || row.envOverrides().missing())) {
            throw bad(row, "required <manifest>.env sidecar is missing or out of sync");
        }
        if (row.envOverrides() != null) {
            var env = row.envOverrides();
            for (String name : env.set().keySet()) {
                if (name.isEmpty() || name.indexOf('=') >= 0 || name.indexOf(0) >= 0 || env.set().get(name).indexOf(0) >= 0) {
                    throw bad(row, "invalid environment override");
                }
            }
        }
        String framework = launch.testFramework();
        if (framework != null && !framework.isBlank()
                && !Set.of("JUnitTestFramework", "JUnitPlatformTestFramework", "JUnit", "JUnitPlatform")
                        .contains(framework.substring(framework.lastIndexOf('.') + 1))) {
            throw bad(row, "unsupported test framework plugin " + framework);
        }
        if (!launch.incompleteFields().isEmpty()) {
            throw bad(row, "incomplete launch metadata: " + launch.incompleteFields());
        }
        List<String> options = new ArrayList<>(row.expandedJvmArgs());
        options.addAll(WorkerLauncher.expandArgFiles(extra, cwd));
        options.addAll(WorkerLauncher.expandArgFiles(WorkerLauncher.environmentOptions(row.envOverrides()), cwd));
        for (String arg : options) {
            if (arg.startsWith("@")) {
                throw new UnreadableArgs(bad(row, "could not open `" + arg.substring(1) + "' as an argument file").getMessage());
            }
            if (arg.indexOf(0) >= 0 || arg.startsWith("-agentpath:") || arg.startsWith("-agentlib:")
                    || arg.startsWith("-Xrun") || arg.startsWith("--class-path=") || arg.startsWith("--module=")
                    || Set.of("-cp", "-classpath", "--class-path", "-jar", "-m", "--module",
                            "--dry-run", "-version", "--version", "--help").contains(arg)) {
                throw bad(row, "unsupported JVM launcher option or native agent");
            }
            if (arg.startsWith("-javaagent:") && !WorkerLauncher.isDropped(arg)) {
                Path path = Path.of(arg.substring("-javaagent:".length()).split("=", 2)[0]);
                if (!Files.isRegularFile(cwd == null ? path : cwd.resolve(path))) {
                    throw bad(row, "missing Java agent " + path.getFileName());
                }
            }
        }
    }

    static final class UnreadableArgs extends IOException {
        UnreadableArgs(String message) { super(message); }
    }

    static IOException bad(ModuleClasspath row, String reason) {
        return new IOException("Cannot run " + row.taskPath() + ": " + reason
                + ". Re-export with axiomExportClasspath or run the full task with gradle " + row.taskPath());
    }
}
