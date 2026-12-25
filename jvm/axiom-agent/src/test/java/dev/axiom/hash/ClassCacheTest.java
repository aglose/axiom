package dev.axiom.hash;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.*;

class ClassCacheTest {
    static byte[] price(int value) {
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "RateTable", null, "java/lang/Object", null);
        var m = writer.visitMethod(Opcodes.ACC_PUBLIC, "price", "()I", null, null);
        m.visitCode();
        m.visitLdcInsn(value);
        m.visitInsn(Opcodes.IRETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test void contentInvalidationAndCorruptCache(@TempDir Path root) throws Exception {
        Path cache = root.resolve("cache"), repo = root.resolve("repo");
        Path file = Files.createDirectories(repo.resolve("build/classes/java/main")).resolve("RateTable.class");
        Files.write(file, price(10));
        var time = Files.getLastModifiedTime(file);
        var before = AxiomCanonicalHasher.hashRepository(repo, null);
        String previous = System.setProperty("axiom.classCache", cache.toString());
        try {
            assertEquals(before, AxiomCanonicalHasher.hashRepository(repo, null));
            assertEquals(before, AxiomCanonicalHasher.hashRepository(repo, null));
            try (var entries = Files.list(cache.resolve("classes-v1"))) {
                Files.writeString(entries.findFirst().orElseThrow(), "corrupt");
            }
            assertEquals(before, AxiomCanonicalHasher.hashRepository(repo, null));
            assertEquals(Files.size(file), price(11).length);
            Files.setLastModifiedTime(Files.write(file, price(11)), time);
            var changed = AxiomCanonicalHasher.hashRepository(repo, null);
            assertNotEquals(before, changed);
            System.clearProperty("axiom.classCache");
            assertEquals(changed, AxiomCanonicalHasher.hashRepository(repo, null));
            System.setProperty("axiom.classCache", cache.toString());
            Files.delete(file);
            assertEquals(Map.of(), AxiomCanonicalHasher.hashRepository(repo, null));
        } finally {
            if (previous == null) System.clearProperty("axiom.classCache");
            else System.setProperty("axiom.classCache", previous);
        }
    }
}
