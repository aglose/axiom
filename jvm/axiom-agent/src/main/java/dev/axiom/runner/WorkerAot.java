package dev.axiom.runner;

import dev.axiom.runner.AxiomRunner.ModuleClasspath;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/** JDK 25 Leyden training, limited to JAR-only classpaths. Never run tests to train an archive. */
final class WorkerAot {
    private final Path directory;
    private Path workerJar;

    WorkerAot(Path directory) {
        this.directory = directory;
    }

    /** A CDS archive needs stable paths, digests and timestamps across coordinator invocations. */
    private Path workerJar(Path classes) throws IOException {
        if (workerJar != null) return workerJar;
        Files.createDirectories(directory);
        Path tmp = Files.createTempFile(directory, ".worker-", ".jar");
        try {
            try (var out = new JarOutputStream(Files.newOutputStream(tmp)); var files = Files.walk(classes)) {
                for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                    var entry = new JarEntry(classes.relativize(file).toString().replace(File.separatorChar, '/'));
                    entry.setTime(0);
                    out.putNextEntry(entry);
                    Files.copy(file, out);
                    out.closeEntry();
                }
            }
            String digest = HexFormat.of().formatHex(WorkerKey.sha256().digest(Files.readAllBytes(tmp)));
            Path target = directory.resolve("worker-" + digest + ".jar");
            if (!Files.isRegularFile(target) || Files.mismatch(tmp, target) != -1) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            workerJar = target;
            return target;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Adds the AOT flags only after training succeeded. The JVM's auto mode handles an invalid archive. */
    synchronized Path configure(ModuleClasspath row, String java, List<String> args, Path classes, Path tmp) {
        if (WorkerLauncher.javaFeatureVersion(Path.of(java)) != 25
                || !WorkerLauncher.environmentOptions(row.envOverrides()).isEmpty()
                || row.launch().envOverridesHash() != null
                || args.stream().anyMatch(a -> a.startsWith("-javaagent:") || a.startsWith("-XX:AOT")
                        || a.startsWith("-Xshare") || a.startsWith("-XX:SharedArchiveFile"))
                || row.rawEntries().stream().anyMatch(e -> !e.endsWith(".jar") || !Files.isRegularFile(Path.of(e)))) {
            return classes;
        }
        try {
            Path jar = workerJar(classes);
            // Every fork has its own worker number, but the training process only loads framework classes.
            List<String> stable = args.stream().filter(a -> !a.startsWith("-Dorg.gradle.test.worker=")).toList();
            String key = WorkerKey.compute(row, java, stable, jar);
            Path archive = directory.resolve("worker-" + key + ".aot");
            if (!Files.isRegularFile(archive) || Files.size(archive) == 0) train(row, java, stable, jar, tmp, archive);
            args.add("-XX:AOTMode=auto");
            args.add("-XX:AOTCache=" + archive);
            if (Boolean.getBoolean("axiom.runner.trace")) System.err.println("[axiom-trace] using AOT cache " + archive);
            return jar;
        } catch (IOException | RuntimeException failure) {
            System.err.println("[axiom-runner] AOT unavailable for " + row.taskPath() + ", using normal launch: "
                    + failure.getMessage());
            return classes;
        }
    }

    private void train(ModuleClasspath row, String java, List<String> options, Path jar, Path tmp, Path archive)
            throws IOException {
        Path temp = Files.createTempFile(directory, ".training-", ".aot");
        Path argFile = Files.createTempFile(tmp, "training-", ".args");
        try {
            List<String> training = new ArrayList<>(options);
            training.add("-XX:AOTCacheOutput=" + temp);
            training.add("-cp");
            training.add(String.join(File.pathSeparator, row.rawEntries()) + File.pathSeparator + jar);
            training.add(AxiomWorkerMain.class.getName());
            training.add("--train");
            Files.writeString(argFile, WorkerLauncher.argFileContent(training));
            long start = System.nanoTime();
            ProcessBuilder pb = new ProcessBuilder(java, "@" + argFile);
            if (row.workingDir() != null) pb.directory(row.workingDir().toFile());
            Process process = pb.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0 || Files.size(temp) == 0) {
                    throw new IOException("JDK 25 could not create the archive");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("AOT training interrupted", e);
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            }
            Files.move(temp, archive, StandardCopyOption.REPLACE_EXISTING);
            System.err.printf("[axiom-runner] trained %s AOT cache in %d ms%n", row.taskPath(),
                    (System.nanoTime() - start) / 1_000_000L);
        } finally {
            Files.deleteIfExists(argFile);
            Files.deleteIfExists(temp);
            Files.deleteIfExists(Path.of(temp + ".config"));
        }
    }
}
