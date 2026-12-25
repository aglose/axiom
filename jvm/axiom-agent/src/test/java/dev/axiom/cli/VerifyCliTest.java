package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VerifyCliTest {
    @TempDir Path repo;

    private int verify(Path actual, String... more) throws Exception {
        Path golden = repo.resolve("golden.axg");
        // Two sealed tests with unchanged dependencies and one unsealed test that must run.
        Files.writeString(golden, "#AXIOM-GOLDEN-V3 0 3\nT\tdemo.T#a\t1\t1\t10\tH:demo/A\n"
                + "T\tdemo.T#b\t1\t1\t10\tH:demo/B\n"
                + "T\tdemo.T#c\t1\t0\t10\tH:demo/C\n");
        var args = new java.util.ArrayList<>(List.of("verify", "--repo", repo.toString(),
                "--golden", golden.toString(), "--actual-witness-dir", actual.toString()));
        args.addAll(List.of(more));
        return AxiomMain.runCli(args.toArray(String[]::new));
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

    private static String encode(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes());
    }

    @Test
    void theReportTellsARetryThatPassedFromAFailure() throws Exception {
        Path actual = Files.createDirectory(repo.resolve("actual"));
        Path file = actual.resolve("lib_test.jsonl");
        // Gradle's retry plugin ran a twice. b is parameterized: another passing row does not excuse its failure.
        String[][] results = {{"FAILURE", "a()"}, {"SUCCESS", "a()"}, {"SUCCESS", "b(int)[1]"}, {"FAILURE", "b(int)[2]"},
                {"FAILURE", "c()"}};
        var witnesses = new StringBuilder();
        var ledger = new StringBuilder("AXIOM1\t" + encode("/lib") + "\t" + encode("test") + "\n");
        for (String[] r : results) {
            witnesses.append("{\"test\":\"demo.T#%s\",\"passed\":%s,\"task_dir\":\"/lib\",\"task_name\":\"test\"}\n"
                    .formatted(r[1].charAt(0), r[0].equals("SUCCESS")));
            ledger.append(r[0]).append('\t').append(encode("demo.T#" + r[1])).append('\n');
        }
        Files.writeString(file, witnesses);
        Files.writeString(Path.of(file + ".gradle"), ledger + "END\t" + results.length + "\n");
        Files.writeString(Path.of(file + ".expected"), "EXPECTED\t" + encode("/lib\ntest"));

        Path report = repo.resolve("out/verify.json");
        assertEquals(2, verify(actual, "--report-out", report.toString()));
        assertEquals("""
                {"axiomVerifyReport":1,"result":"missed","tests":3,"selected":1,"missingResults":0,"unreadableResults":0,\
                "knownFailures":0,"newFailures":["demo.T#a","demo.T#b","demo.T#c"],"missedFailures":["demo.T#a","demo.T#b"],\
                "flaky":["demo.T#a"]}
                """, Files.readString(report));
        // A run that cannot verify leaves no report of an earlier one
        assertEquals(1, verify(repo.resolve("none"), "--report-out", report.toString()));
        assertFalse(Files.exists(report));
    }
}
