package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PromotionTest {
    @TempDir Path root;

    @Test void promoteAndReselect() throws Exception {
        Path classes = Files.createDirectories(root.resolve("build/classes"));
        try (var in = Promotion.class.getResourceAsStream("Promotion.class")) {
            Files.copy(in, classes.resolve("Promotion.class"));
        }
        Path base = root.resolve("base.axg");
        Path witnesses = Files.createDirectory(root.resolve("fresh"));
        AxiomMain.runSnapshot(root, witnesses, base, null);
        int count = AxiomMain.readGolden(base).atoms().size() + 2;
        Files.writeString(base, Files.readString(base).replaceFirst("V3 [0-9]+ 0", "V3 " + count + " 3"));
        Files.writeString(base, """
                A\tFILE:config.txt\tabsent
                A\tH:removed/Class\told
                T\tA#changed\t1\t1\t1\tH:removed/Class
                T\tB#same\t1\t1\t42\tH:dev/axiom/cli/Promotion,FILE:config.txt
                T\tC#gone\t1\t1\t2\tH:removed/Class
                """, java.nio.file.StandardOpenOption.APPEND);
        Path revision = Files.writeString(root.resolve("revision"), "old");
        Path status = Files.writeString(root.resolve("status"), "axiom-build-status 1\noutcome=success\nfinishedAtMs=" + System.currentTimeMillis());
        Path ids = Files.writeString(root.resolve("ids"), "A#changed\nB#same\nD#new\n");
        Path out = root.resolve("next");
        String[] args = {"promote", "--repo", root.toString(), "--golden", base.toString(),
                "--witness-dir", witnesses.toString(), "--inventory", ids.toString(), "--out", out.toString(),
                "--results-revision", revision.toString(), "--target-revision", "head", "--build-status", status.toString()};
        assertThrows(IOException.class, () -> AxiomMain.runCli(args));
        Files.writeString(revision, "head\n");
        String records = """
                {"capture_v":4,"test":"A#changed","passed":true,"sealed":true,"atoms":["H:dev/axiom/cli/Promotion"]}
                {"capture_v":4,"test":"D#new","passed":true,"sealed":true,"atoms":["H:dev/axiom/cli/Promotion"]}
                """;
        Path file = Files.writeString(witnesses.resolve("results.jsonl"), records.lines().findFirst().orElseThrow());
        assertThrows(IOException.class, () -> AxiomMain.runCli(args));
        Files.writeString(file, records.replaceFirst("true", "false"));
        assertThrows(IOException.class, () -> AxiomMain.runCli(args));
        assertFalse(Files.exists(out));
        Files.writeString(file, records);
        assertEquals(0, AxiomMain.runCli(args));
        Path next = out.resolve("golden.axb");
        var store = AxiomMain.readGolden(next);
        assertEquals(Set.of("A#changed", "B#same", "D#new"), store.tests().keySet());
        assertEquals(42, store.tests().get("B#same").durationUs());
        assertFalse(store.atoms().containsKey("H:removed/Class"));
        assertTrue(AxiomMain.computeSelection(root, next, null).toRun().isEmpty());
        Files.writeString(root.resolve("config.txt"), "new value");
        assertEquals(Set.of("B#same"), AxiomMain.computeSelection(root, next, null).toRun());
        assertThrows(IOException.class, () -> AxiomMain.runCli(args));
    }
}
