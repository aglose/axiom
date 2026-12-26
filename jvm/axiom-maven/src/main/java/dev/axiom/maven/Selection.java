package dev.axiom.maven;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The file of {@code axiom select --gradle-filter-out}: lines of {@code owner<TAB>test}, where the owner is a
 * module ({@code group:artifact}) or one of its executions ({@code group:artifact:test@default-test}).
 *
 * @param problem why nothing can be left out on the strength of this file, or null
 */
record Selection(List<Line> lines, String problem) {

    /** @param method null for the whole class */
    record Line(String owner, String className, String method) {}

    private static final Pattern CLASS_SEGMENT = Pattern.compile("\\[(?:runner|class):([^\\]]+)]");

    static Selection read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return new Selection(List.of(), "the selection file " + file + " does not exist");
        var lines = new ArrayList<Line>();
        for (String line : Files.readAllLines(file)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            int tab = line.indexOf('\t');
            if (tab <= 0) {
                return new Selection(List.of(), "the selection file names no module for " + line.trim()
                        + ". Write it with axiomatic select --manifest and --gradle-filter-out");
            }
            Line parsed = parse(line.substring(0, tab), line.substring(tab + 1));
            if (parsed == null) return new Selection(List.of(), "the selection file has a line Axiomatic cannot read: " + line);
            lines.add(parsed);
        }
        return new Selection(lines, null);
    }

    private static Line parse(String owner, String id) {
        if (id.startsWith("[engine:")) {
            Matcher m = CLASS_SEGMENT.matcher(id);
            return m.find() ? new Line(owner, m.group(1), null) : null;
        }
        int hash = id.indexOf('#');
        String cls = hash < 0 ? id : id.substring(0, hash);
        if (cls.isBlank()) return null;
        if (hash < 0 || hash == id.length() - 1) return new Line(owner, cls, null);
        String method = id.substring(hash + 1);
        int cut = 0;
        while (cut < method.length() && method.charAt(cut) != '[' && method.charAt(cut) != '(') cut++;
        String name = method.substring(0, cut);
        // Surefire's own syntax gives a meaning to other characters: run the class then
        if (name.isEmpty() || !name.chars().allMatch(Character::isJavaIdentifierPart)) return new Line(owner, cls, null);
        return new Line(owner, cls, cut < method.length() ? name + "*" : name);
    }

    /** The value of Surefire's {@code test} parameter that runs the tests of these lines. */
    static String pattern(List<Line> lines) {
        Map<String, Set<String>> methods = new LinkedHashMap<>();
        var whole = new TreeSet<String>();
        for (Line line : lines) {
            if (line.method == null) whole.add(line.className);
            else methods.computeIfAbsent(line.className, k -> new TreeSet<>()).add(line.method);
        }
        var patterns = new ArrayList<String>();
        for (String cls : whole) {
            patterns.add(cls);
            patterns.add(cls + "$*"); // a pattern for the class leaves out the tests of its nested classes
        }
        methods.forEach((cls, names) -> {
            if (!whole.contains(cls)) patterns.add(cls + "#" + String.join("+", names));
        });
        return String.join(",", patterns);
    }
}
