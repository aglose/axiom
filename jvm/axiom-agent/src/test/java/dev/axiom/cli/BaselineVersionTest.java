package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.*;
import dev.axiom.store.AxiomBinaryStore;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BaselineVersionTest {
    @Test void refuseStaleAndPartialInputs(@TempDir Path root) throws Exception {
        Path text = root.resolve("store.axg"), packed = root.resolve("store.axb"), delta = root.resolve("delta.axd");
        for (String header : List.of("#AXIOM-GOLDEN-V2", "#AXIOM-GOLDEN-V3 1 0", "#AXIOM-GOLDEN-V4 1 1")) {
            Files.writeString(text, header + "\nA\tH:A\t1\n");
            assertThrows(IOException.class, () -> AxiomMain.computeSelection(root, text, null));
        }
        Path witnesses = Files.createDirectory(root.resolve("w"));
        String[] args = {"snapshot", "--repo", root.toString(), "--witness-dir", witnesses.toString(), "--out", text.toString()};
        assertThrows(IOException.class, () -> AxiomMain.runCli(args));
        Files.writeString(witnesses.resolve("old.jsonl"), "{\"test\":\"A#t\",\"rec_v\":2,\"passed\":true,\"atoms\":[\"H:A\"]}");
        assertThrows(IOException.class, () -> AxiomMain.runCli(args));
        Files.writeString(witnesses.resolve("old.jsonl"),
                "{\"capture_v\":4,\"test\":\"A#t\",\"passed\":true,\"atoms\":[\"H:A\"]}");
        assertThrows(IOException.class, () -> AxiomMain.runCli(args));
        for (Path path : List.of(packed, delta)) {
            try (var data = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(path)))) {
                data.writeInt(path.equals(packed) ? 0x41584232 : 0x41584433);
                data.writeInt(0);
                data.writeInt(0);
            }
        }
        for (org.junit.jupiter.api.function.Executable read : List.<org.junit.jupiter.api.function.Executable>of(
                () -> AxiomMain.computeSelection(root, packed, null), () -> AxiomMain.readTestDurations(packed),
                () -> AxiomBinaryStore.readAtomHashes(packed), () -> AxiomBinaryStore.readDelta(delta))) {
            String message = assertThrows(IOException.class, read).getMessage();
            assertTrue(message.contains("v0.12.x or older") && message.contains("capture"), message);
        }
        var old = new AxiomMain.GoldenStore(Map.of("H:A","1"), Map.of(
                "A#t", new AxiomMain.WitnessRecord("A#t",true,true,1,List.of("H:A"))));
        var head = new AxiomMain.GoldenStore(Map.of(), Map.of());
        var change = AxiomBinaryStore.computeDelta("a", "b", old, head);
        AxiomBinaryStore.writeDelta(delta, change);
        assertEquals(head, AxiomBinaryStore.applyDelta(old, AxiomBinaryStore.readDelta(delta)));
        assertThrows(IllegalArgumentException.class, () -> AxiomBinaryStore.applyDelta(head, change));
        AxiomBinaryStore.writeBinary(packed, old);
        for (Path path : List.of(packed, delta)) {
            Files.write(path, Arrays.copyOf(Files.readAllBytes(path), (int) Files.size(path) - 1));
        }
        assertThrows(IOException.class, () -> AxiomMain.computeSelection(root, packed, null));
        assertThrows(IOException.class, () -> AxiomBinaryStore.readDelta(delta));
    }
}
