package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VerifyCliTest {
    @TempDir Path repo;

    private int verify(Path actual) throws Exception {
        Path golden = repo.resolve("golden.axg");
        // Two sealed tests with unchanged dependencies and one unsealed test that must run.
        Files.writeString(golden, "#AXIOM-GOLDEN-V3 0 3\nT\tdemo.T#a\t1\t1\t10\tH:demo/A\n"
                + "T\tdemo.T#b\t1\t1\t10\tH:demo/B\n"
                + "T\tdemo.T#c\t1\t0\t10\tH:demo/C\n");
        return AxiomMain.runCli("verify", "--repo", repo.toString(),
                "--golden", golden.toString(), "--actual-witness-dir", actual.toString());
    }

    @Test
    void missingDirectoryEmptyDirectoryAndPartialRunAreIncomplete() throws Exception {
        Path actual = repo.resolve("actual");
        assertEquals(1, verify(actual));
        Files.createDirectory(actual);
        assertEquals(1, verify(actual));
        Files.writeString(actual.resolve("one.jsonl"), """
                {"test":"demo.T#a","passed":true}
                {"test":"demo.T#c","passed":true}
                """);
        assertEquals(1, verify(actual));
        Files.writeString(Files.createDirectory(actual.resolve("nested")).resolve("two.jsonl"),
                "{\"test\":\"demo.T#b\",\"passed\":true}\n");
        assertEquals(0, verify(actual));
    }

    @Test
    void aFailedSkipWinsOverRetriesAndMissingEvidence() throws Exception {
        Path file = repo.resolve("run.jsonl");
        Files.writeString(file, """
                {"test":"demo.T#a","passed":false}
                {"test":"demo.T#a","passed":true}
                """);
        assertEquals(2, verify(file));
        Files.writeString(repo.resolve("retry.jsonl"), """
                {"test":"demo.T#a","passed":true}
                {"test":"demo.T#b","passed":true}
                """);
        assertEquals(2, verify(repo));
    }

    @Test
    void onlySkippedIdsNeedPassingEvidence() throws Exception {
        Path file = repo.resolve("run.jsonl");
        Files.writeString(file, """
                {"test":"demo.T#a","passed":true}
                {"test":"demo.T#b","passed":true}
                {"test":"demo.T#c","passed":false}
                """);
        assertEquals(0, verify(file));
    }
}
