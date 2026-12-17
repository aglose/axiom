package dev.axiom.apksim;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import dev.axiom.apksim.ApksimBridge.ApksimDeps;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;

/** APKSim v1 uses JVM internal names and indexes into a shared class dictionary. */
final class ApksimInputs {
    private ApksimInputs() {}

    static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT)
            .serializeNulls().disableHtmlEscaping().create();

    record Baseline(int version, String baseRevision, String target, String variant,
                    String goldenSha256, String depsSha256) {
        static Baseline of(Path golden, Path deps, String revision, String target, String variant) throws IOException {
            return new Baseline(1, revision, target, variant, sha256(golden), sha256(deps));
        }
    }

    static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) != -1; ) digest.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static void write(Path path, Object value) throws IOException {
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        try (var out = Files.newBufferedWriter(path)) {
            JSON.toJson(value, out);
            out.newLine();
        }
    }

    static <T> T read(Path path, Class<T> type) throws IOException {
        try (var in = Files.newBufferedReader(path)) {
            T value = JSON.fromJson(in, type);
            if (value == null) throw new IOException("Empty JSON in " + path);
            return value;
        } catch (JsonParseException ex) {
            throw new IOException("Invalid JSON in " + path + ": " + ex.getMessage(), ex);
        }
    }

    private static boolean blank(String value, int start, int end) {
        for (int i = start; i < end; i++) if (!Character.isWhitespace(value.charAt(i))) return false;
        return true;
    }

    static String testId(String id) throws IOException {
        if (id == null) throw new IOException("Null test ID");
        int sep = id.indexOf('#');
        if (sep <= 0 || blank(id, 0, sep) || blank(id, sep + 1, id.length())
                || id.indexOf('\n') >= 0 || id.indexOf('\r') >= 0 || id.indexOf('\t') >= 0) {
            throw new IOException("Expected Class#method, got '" + id + "'");
        }
        return id;
    }

    static Set<String> ids(Path file) throws IOException {
        Set<String> ids = new TreeSet<>();
        try (var in = Files.newBufferedReader(file)) {
            for (String line; (line = in.readLine()) != null; ) {
                if (!line.isBlank()) ids.add(testId(line));
            }
        }
        return ids;
    }

    record Recording(boolean versioned, List<String> classes, Map<String, int[]> tests) {
        Predicate<String> affectedBy(Set<String> changed) {
            // Resolve each name once. A commonly reached class can appear in millions of edges.
            boolean[] hit = new boolean[classes.size()];
            boolean any = false;
            if (!changed.isEmpty()) {
                Set<String> lookup = new HashSet<>(changed);
                for (int i = 0; i < hit.length; i++) {
                    hit[i] = lookup.contains(classes.get(i));
                    any |= hit[i];
                }
            }
            boolean scan = any;
            return id -> {
                int[] indexes = tests.get(id);
                if (indexes == null || indexes.length == 0) return true;
                if (!scan) return false;
                for (int index : indexes) if (hit[index]) return true;
                return false;
            };
        }

        // The CLI keeps the compact int arrays. Only the public readDeps API needs the expanded sets.
        ApksimDeps expand() {
            Map<String, Set<String>> expanded = new HashMap<>();
            tests.forEach((id, indexes) -> {
                Set<String> reached = new HashSet<>();
                for (int index : indexes) reached.add(classes.get(index));
                expanded.put(id, reached);
            });
            return new ApksimDeps(classes, expanded);
        }
    }

    private static int index(JsonReader in) throws IOException {
        if (in.peek() != JsonToken.NUMBER) throw new IOException("Expected integer at " + in.getPath());
        try {
            int n = in.nextInt();
            if (n >= 0) return n;
        } catch (NumberFormatException ignored) {
            // Reject fractions and indexes outside the integer range.
        }
        throw new IOException("Invalid nonnegative integer at " + in.getPath());
    }

    static Recording recording(Path path) throws IOException {
        try (var raw = new BufferedInputStream(Files.newInputStream(path))) {
            raw.mark(2);
            boolean gzip = raw.read() == 0x1f && raw.read() == 0x8b;
            raw.reset();
            try (var in = new JsonReader(new InputStreamReader(gzip ? new GZIPInputStream(raw, 65536) : raw,
                    StandardCharsets.UTF_8.newDecoder()))) {
                in.setStrictness(Strictness.STRICT);
                return parse(in);
            }
        } catch (IOException | IllegalStateException ex) {
            throw new IOException("Invalid APKSim recording " + path + ": " + ex.getMessage()
                    + ". Record the full suite again with --record-deps.", ex);
        }
    }

    private static Recording parse(JsonReader in) throws IOException {
        List<String> classes = new ArrayList<>();
        Map<String, int[]> tests = new HashMap<>();
        Set<String> fields = new HashSet<>();
        int highest = -1;
        int[] buf = new int[64];
        in.beginObject();
        while (in.hasNext()) {
            String key = in.nextName();
            if (!fields.add(key)) throw new IOException("Duplicate field " + key);
            switch (key) {
                case "version" -> {
                    if (index(in) != 1) throw new IOException("Unsupported recording version (expected 1)");
                }
                case "classes" -> {
                    in.beginArray();
                    while (in.hasNext()) {
                        if (in.peek() != JsonToken.STRING) throw new IOException("Expected class name");
                        String name = in.nextString();
                        if (name.isBlank() || name.contains(".")) throw new IOException("Invalid internal name " + name);
                        classes.add(name);
                    }
                    in.endArray();
                }
                case "tests", "sources" -> {
                    boolean test = key.equals("tests");
                    in.beginObject();
                    while (in.hasNext()) {
                        String id = in.nextName();
                        int size = 0;
                        in.beginArray();
                        while (in.hasNext()) {
                            int n = index(in);
                            highest = Math.max(highest, n);
                            if (test) {
                                if (size == buf.length) buf = Arrays.copyOf(buf, size * 2);
                                buf[size++] = n;
                            }
                        }
                        in.endArray();
                        if (test && tests.put(testId(id), Arrays.copyOf(buf, size)) != null) {
                            throw new IOException("Duplicate test " + id);
                        }
                    }
                    in.endObject();
                }
                default -> in.skipValue(); // packages, apks, named, etc.
            }
        }
        in.endObject();
        if (in.peek() != JsonToken.END_DOCUMENT || !fields.containsAll(Set.of("classes", "tests")) || tests.isEmpty()) {
            throw new IOException("Expected classes and a nonempty tests map");
        }
        if (highest >= classes.size()) throw new IOException("Class index out of bounds: " + highest);
        return new Recording(fields.contains("version"), classes, tests);
    }
}
