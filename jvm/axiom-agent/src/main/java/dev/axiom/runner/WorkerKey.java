package dev.axiom.runner;

import dev.axiom.runner.AxiomRunner.ModuleClasspath;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** Only used for opt-in reuse. A replaced JAR, SDK property or generated resource changes the key. */
final class WorkerKey {
    private final MessageDigest digest = sha256();

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private void add(String text) {
        digest.update(text.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }

    private void file(Path file) throws IOException {
        add(file.toString());
        add(Long.toString(Files.size(file)));
        try (var sink = new DigestOutputStream(OutputStream.nullOutputStream(), digest)) {
            Files.copy(file, sink);
        }
    }

    // An idle worker is local to this process. On Unix a write changes inode ctime even if
    // mtime is restored. Avoid streaming hundreds of MB of dependencies for every daemon RPC.
    // For a persisted AOT archive, or filesystems without ctime, always digest the full bytes.
    private void localArchive(Path file) throws IOException {
        try {
            var attrs = Files.readAttributes(file, "unix:dev,ino,ctime,lastModifiedTime,size");
            add(file.toRealPath().toString());
            for (String field : List.of("dev", "ino", "ctime", "lastModifiedTime", "size")) add(attrs.get(field).toString());
        } catch (UnsupportedOperationException | IllegalArgumentException unsupported) {
            file(file);
        }
    }

    static String compute(ModuleClasspath row, String java, List<String> args, Path worker) throws IOException {
        WorkerKey key = new WorkerKey();
        Path binary = Path.of(java).toRealPath();
        key.file(binary);
        key.file(binary.getParent().getParent().resolve("release"));
        key.add(row.key());
        key.add(String.valueOf(row.workingDir()));
        key.add(String.valueOf(row.launch().envOverridesHash()));
        for (String arg : WorkerLauncher.environmentOptions(row.envOverrides())) key.add(arg);
        for (String arg : args) key.add(arg);
        for (String path : row.rawEntries()) {
            Path root = Path.of(path);
            if (Files.isDirectory(root)) {
                key.add(path);
                try (var files = Files.walk(root)) {
                    for (Path file : files.sorted().toList()) {
                        if (Files.isSymbolicLink(file)) throw new IOException("linked classpath entry");
                        if (Files.isRegularFile(file)) key.file(file);
                    }
                }
            } else if (worker == null && path.endsWith(".jar")) key.localArchive(root);
            else key.file(root);
        }
        if (worker != null) key.file(worker);
        return HexFormat.of().formatHex(key.digest.digest());
    }
}
