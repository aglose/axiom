package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.store.AxiomBinaryStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link AxiomMain#readTestDurations} must give exactly the ids and durations of
 * {@link AxiomMain#readGolden}: the runner schedules with one where it used to load the other.
 */
class GoldenTestDurationsTest {

    /** What the runner took from a fully loaded store before. */
    private static Map<String, Long> viaFullLoad(Path golden) throws IOException {
        Map<String, Long> out = new TreeMap<>();
        for (AxiomMain.WitnessRecord r : AxiomMain.readGolden(golden).tests().values()) {
            out.put(r.testId(), r.durationUs());
        }
        return out;
    }

    private static void assertSameAsFullLoad(Path golden) throws IOException {
        Map<String, Long> expected = viaFullLoad(golden);
        Map<String, Long> actual = AxiomMain.readTestDurations(golden);
        assertEquals(expected, actual);
        // ALL runs the tests in this order
        assertEquals(new ArrayList<>(expected.keySet()), new ArrayList<>(actual.keySet()));
    }

    @Test
    void textStoreGivesTheIdsAndDurationsOfAFullLoad(@TempDir Path temp) throws Exception {
        String atoms = "M:com/app/A#foo()V,H:com/app/A,R:compose:title";
        String text = "#AXIOM-GOLDEN-V3 2 9\n"
                + "A\tM:com/app/A#foo()V\t1111111111111111\n"
                + "A\tT\tnot-a-test-although-its-key-is-T\n"
                + "T\tcom.app.ATest#plain\t1\t1\t1234\t" + atoms + "\n"
                + "T\tcom.app.ATest#no atoms\t1\t1\t0\t\n"
                + "T\tcom.app.ATest#ends in a space \t0\t1\t77\t" + atoms + "\n"
                + "T\tcom.app.ATest#has, a comma and a # in it\t1\t0\t9223372036854775807\t" + atoms + "\n"
                + "T\tcom.app.ÜnïcodeTest#名前 ✓\t1\t1\t42\t" + atoms + "\n"
                + "T\t[engine:junit-jupiter]/[class:com.app.BTest]/[method:b()]\t1\t1\t5\t" + atoms + "\n"
                + "T\t\t1\t1\t3\t" + atoms + "\n"
                // the same test again: the later line counts
                + "T\tcom.app.ATest#plain\t1\t1\t999\t" + atoms + "\n"
                // not tests: too few fields, another first field, a comment, an empty line
                + "T\tcom.app.ATest#five fields\t1\t1\t8\n"
                + "TT\tcom.app.ATest#other kind\t1\t1\t8\t" + atoms + "\n"
                + "#T\tcom.app.ATest#comment\t1\t1\t8\t" + atoms + "\n"
                + "\n"
                + "\tcom.app.ATest#no kind\t1\t1\t8\t" + atoms + "\n"
                // more fields than the format has, and a last line without a line end
                + "T\tcom.app.ATest#extra\t1\t1\t6\t" + atoms + "\tmore\n"
                + "T\tcom.app.ZTest#last\t1\t1\t11\t" + atoms;
        Path golden = temp.resolve("golden.axg");
        Files.writeString(golden, text, StandardCharsets.UTF_8);

        assertThrows(IOException.class, () -> AxiomMain.readGolden(golden));
        Map<String, Long> durations = AxiomMain.readTestDurations(golden);
        assertEquals(9, durations.size());
        assertEquals(999L, durations.get("com.app.ATest#plain"));
        assertEquals(77L, durations.get("com.app.ATest#ends in a space "));
        assertEquals(Long.MAX_VALUE, durations.get("com.app.ATest#has, a comma and a # in it"));
        assertEquals(11L, durations.get("com.app.ZTest#last"));

        Path crlf = temp.resolve("crlf.axg");
        Files.writeString(crlf, text.replace("\n", "\r\n"), StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> AxiomMain.readGolden(crlf));
        assertEquals(durations, AxiomMain.readTestDurations(crlf));
    }

    @Test
    void textStoreWithLinesLongerThanAnyBufferGivesTheSame(@TempDir Path temp) throws Exception {
        Random random = new Random(34L);
        StringBuilder text = new StringBuilder("#AXIOM-GOLDEN-V3 2000 300\n");
        for (int a = 0; a < 2_000; a++) {
            text.append("A\tM:com/app/C").append(a).append("#m()V\t").append(Long.toHexString(random.nextLong())).append('\n');
        }
        for (int t = 0; t < 300; t++) {
            // Ids of 1 to 700 characters, so that some are cut by the end of a read
            StringBuilder id = new StringBuilder("com.app.T").append(t).append('#');
            int idLength = 1 + random.nextInt(700);
            for (int i = 0; i < idLength; i++) id.append((char) ('a' + random.nextInt(26)));
            if (t % 7 == 0) id.append(" é名");
            text.append("T\t").append(id).append("\t1\t1\t").append(random.nextInt(5_000_000)).append('\t');
            int atomCount = random.nextInt(4_000);
            for (int a = 0; a < atomCount; a++) {
                if (a > 0) text.append(',');
                text.append("M:com/app/C").append(random.nextInt(2_000)).append("#m()V");
            }
            text.append('\n');
        }
        Path golden = temp.resolve("golden.axg");
        Files.writeString(golden, text, StandardCharsets.UTF_8);
        assertTrue(Files.size(golden) > 8L * 1024L * 1024L, "the store must be far larger than the read buffer");

        assertSameAsFullLoad(golden);
        assertEquals(300, AxiomMain.readTestDurations(golden).size());
    }

    @Test
    void binaryStoreGivesTheIdsAndDurationsOfAFullLoad(@TempDir Path temp) throws Exception {
        Random random = new Random(35L);
        Map<String, String> atoms = new TreeMap<>();
        List<String> keys = new ArrayList<>();
        for (int a = 0; a < 5_000; a++) {
            String key = (a % 50 == 0 ? "RES:assets/ünï/" : "M:com/app/C") + a + "#m()V";
            atoms.put(key, a % 9 == 0 ? "" : Long.toHexString(random.nextLong()));
            keys.add(key);
        }
        Map<String, AxiomMain.WitnessRecord> tests = new TreeMap<>();
        for (int t = 0; t < 1_500; t++) {
            String id = switch (t % 4) {
                case 0 -> "com.app.T" + t + "#plain";
                case 1 -> "com.app.T" + t + "#ends in a space ";
                case 2 -> "com.app.Ünï" + t + "#名前, with a comma";
                default -> "[engine:junit-jupiter]/[class:com.app.T" + t + "]/[method:m()]";
            };
            List<String> witness = new ArrayList<>();
            int atomCount = t % 11 == 0 ? 0 : random.nextInt(200);
            for (int a = 0; a < atomCount; a++) witness.add(keys.get(random.nextInt(keys.size())));
            long duration = t % 13 == 0 ? Long.MAX_VALUE - t : random.nextInt(60_000_000);
            tests.put(id, new AxiomMain.WitnessRecord(id, t % 5 != 0, t % 3 != 0, duration, witness));
        }
        Path golden = temp.resolve("golden.axb");
        AxiomBinaryStore.writeBinary(golden, new AxiomMain.GoldenStore(atoms, tests));

        assertSameAsFullLoad(golden);
        Map<String, Long> durations = AxiomMain.readTestDurations(golden);
        assertEquals(1_500, durations.size());
        for (AxiomMain.WitnessRecord r : tests.values()) {
            assertEquals(r.durationUs(), durations.get(r.testId()), r.testId());
        }

        AxiomBinaryStore.TestTable table = AxiomBinaryStore.readTestTable(golden);
        assertEquals(new ArrayList<>(tests.keySet()), List.of(table.testIds()));
    }

    @Test
    void emptyStoresHaveNoTests(@TempDir Path temp) throws Exception {
        Path text = temp.resolve("empty.axg");
        Files.writeString(text, "", StandardCharsets.UTF_8);
        assertEquals(Map.of(), AxiomMain.readTestDurations(text));

        Path binary = temp.resolve("empty.axb");
        AxiomBinaryStore.writeBinary(binary, new AxiomMain.GoldenStore(Map.of(), Map.of()));
        assertEquals(Map.of(), AxiomMain.readTestDurations(binary));
        assertSameAsFullLoad(binary);
    }

    @Test
    void whatAFullLoadRejectsIsRejected(@TempDir Path temp) throws Exception {
        Path badDuration = temp.resolve("bad-duration.axg");
        Files.writeString(badDuration, "#AXIOM-GOLDEN-V3 0 1\nT\tcom.app.ATest#t\t1\t1\tsoon\tM:a#b()V\n", StandardCharsets.UTF_8);
        assertThrows(NumberFormatException.class, () -> AxiomMain.readGolden(badDuration));
        assertThrows(NumberFormatException.class, () -> AxiomMain.readTestDurations(badDuration));

        Path notUtf8 = temp.resolve("not-utf8.axg");
        byte[] line = "T\tcom.app.ATest#t?\t1\t1\t5\tM:a#b()V\n".getBytes(StandardCharsets.UTF_8);
        line[line.length - "?\t1\t1\t5\tM:a#b()V\n".length()] = (byte) 0xFF;
        Files.write(notUtf8, line);
        assertThrows(IOException.class, () -> AxiomMain.readGolden(notUtf8));
        assertThrows(IOException.class, () -> AxiomMain.readTestDurations(notUtf8));

        Path notAStore = temp.resolve("not-a-store.axb");
        Path real = temp.resolve("real.axb");
        AxiomBinaryStore.writeBinary(real, new AxiomMain.GoldenStore(Map.of("M:a#b()V", "11"), Map.of()));
        Path delta = temp.resolve("delta.axd");
        AxiomBinaryStore.writeDelta(delta, AxiomBinaryStore.computeDelta(
                "a", "b", new AxiomMain.GoldenStore(Map.of(), Map.of()), new AxiomMain.GoldenStore(Map.of("M:a#b()V", "11"), Map.of())));
        Files.copy(delta, notAStore);
        assertThrows(IOException.class, () -> AxiomMain.readGolden(notAStore));
        assertThrows(IOException.class, () -> AxiomMain.readTestDurations(notAStore));
        assertEquals(Map.of(), AxiomMain.readTestDurations(real));
    }
}
