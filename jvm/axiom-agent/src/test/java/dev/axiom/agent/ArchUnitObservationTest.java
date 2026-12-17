package dev.axiom.agent;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArchUnitObservationTest {
    @Test void unfilteredIsolatedForkReportsAbsenceOnlyUntilFirstLoad(@TempDir Path dir) throws Exception {
        var boot = System.getProperty("axiom.test.bootJar");
        var agent = System.getProperty("axiom.test.agentJar");
        var scanner = Files.writeString(dir.resolve("FakeScanner.java"),
                "package com.tngtech.archunit; public class FakeScanner {}");
        var source = Files.writeString(dir.resolve("Driver.java"), """
                import dev.axiom.boot.AxiomProbes;
                public class Driver {
                    public static void main(String[] args) throws Exception {
                        for (int i = 0; i < 3; i++) {
                            String id = "Driver#run" + i;
                            AxiomProbes.beginTest(id);
                            if (i == 1) Class.forName("com.tngtech.archunit.FakeScanner");
                            AxiomProbes.endTest(id, true, 1);
                        }
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", dir.toString(), "-cp", boot, scanner.toString(), source.toString()));
        for (String opts : List.of("isolation=class", "isolation=jvm", "isolation=class,packages=demo")) {
            var output = dir.resolve("test.jsonl");
            Files.deleteIfExists(output);
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-javaagent:" + agent + "=boot=" + boot + ",out=" + output + "," + opts,
                    "-cp", dir.toString(), "Driver").redirectErrorStream(true).start();
            var log = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, process.waitFor(), log);
            var lines = Files.readAllLines(output);
            assertEquals(3, lines.size(), log);
            for (int i = 0; i < 3; i++) {
                assertEquals(i == 0 && opts.equals("isolation=class"),
                        lines.get(i).contains("\"archunit_absent\":true"), opts + " test " + i);
            }
        }
    }
}
