package dev.axiom.runner;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerAotTest {
    @Test
    void trainsOnceLoadsArchiveAndFallsBackOnDamage(@TempDir Path temp) throws Exception {
        String home = System.getenv("AXIOM_TEST_JDK25");
        if (home == null && Runtime.version().feature() == 25) home = System.getProperty("java.home");
        assumeTrue(home != null && WorkerLauncher.environmentOptions(null).isEmpty(),
                "Run with AXIOM_TEST_JDK25 pointing to a JDK 25 installation and no environment JVM flags");
        String binary = Path.of(home, "bin", "java").toString();
        Path fixture = temp.resolve("test.jar");
        Path dir = Files.createDirectories(temp.resolve("classes"));
        String name = WorkerOutputFixture.class.getName();
        String entry = name.replace('.', '/') + ".class";
        byte[] bytes;
        try (var in = getClass().getClassLoader().getResourceAsStream(entry)) {
            bytes = in.readAllBytes();
        }
        Files.createDirectories(dir.resolve(entry).getParent());
        Files.write(dir.resolve(entry), bytes);
        try (var out = new JarOutputStream(Files.newOutputStream(fixture))) {
            out.putNextEntry(new JarEntry(entry));
            out.write(bytes);
        }
        String cp = String.join(File.pathSeparator, fixture.toString(), jar(org.junit.Test.class), jar(org.hamcrest.Matcher.class));
        Path log = temp.resolve("jvm.log");
        var launch = new AxiomRunner.Launch(temp, binary, List.of("-Xlog:aot=info:file=" + log), List.of(dir), 0, null);
        Path manifest = temp.resolve("manifest");
        Files.writeString(manifest, ":prices\ttest\t" + temp + "\t" + cp + "\t\t\t" + launch.encode() + "\n");
        Map<String, String> options = Map.of("aot-cache", temp.toString());
        for (int i = 0; i < 3; i++) {
            AxiomRunner.configureWorkerOptions(options, false);
            var result = AxiomRunner.run(manifest, List.of(name + "#prints"), null, 1);
            assertEquals(1, result.passed(), () -> result.failures().toString());
            try (var files = Files.list(temp)) {
                var archives = files.filter(path -> path.toString().endsWith(".aot")).toList();
                assertEquals(1, archives.size());
                if (i == 1) {
                    assertTrue(Files.readString(log).contains("Using AOT-linked classes: true"), Files.readString(log));
                    Files.writeString(archives.get(0), "damaged");
                }
            }
        }
    }

    private static String jar(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }
}
