package dev.axiom.maven;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** The XML reports that one execution wrote: what Maven, independently of Axiom's agent, saw of its tests. */
final class Reports {

    /** @param state SUCCESS, FAILURE or SKIPPED */
    record Result(String state, String className, String name) {}

    private final Path dir;
    private final Path testClasses;
    /** The classes that have a text as their {@code @DisplayName}, or as another constant. */
    private final Map<String, List<String>> displayNames = new HashMap<>();
    /** Reports of earlier executions and builds, with what tells whether they were written again. */
    private final Map<Path, String> before;

    Reports(File dir, Path testClasses) throws IOException {
        this.testClasses = testClasses;
        this.dir = dir.toPath();
        this.before = stamps();
    }

    private Map<Path, String> stamps() throws IOException {
        Map<Path, String> stamps = new HashMap<>();
        if (!Files.isDirectory(dir)) return stamps;
        try (var files = Files.newDirectoryStream(dir, "TEST-*.xml")) {
            for (Path file : files) stamps.put(file, Files.getLastModifiedTime(file) + " " + Files.size(file));
        }
        return stamps;
    }

    /** The results in the reports written since this object was made; null when there is no such report. */
    List<Result> read(String suffix) throws IOException {
        List<Result> results = new ArrayList<>();
        boolean any = false;
        for (var report : stamps().entrySet()) {
            if (report.getValue().equals(before.get(report.getKey()))) continue;
            any = true;
            try (InputStream in = Files.newInputStream(report.getKey())) {
                read(in, suffix.isEmpty() ? "" : "(" + suffix + ")", results);
            } catch (XMLStreamException e) {
                throw new IOException("Cannot read " + report.getKey() + ": " + e.getMessage(), e);
            }
        }
        return any ? results : null;
    }

    private void read(InputStream in, String suffix, List<Result> all) throws XMLStreamException, IOException {
        List<Result> results = new ArrayList<>();
        String suite = "";
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        XMLStreamReader xml = factory.createXMLStreamReader(in);
        String cls = null, name = null, state = null;
        while (xml.hasNext()) {
            int event = xml.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                switch (xml.getLocalName()) {
                    case "testsuite" -> {
                        suite = String.valueOf(xml.getAttributeValue(null, "name"));
                        if (suite.endsWith(suffix)) suite = suite.substring(0, suite.length() - suffix.length());
                    }
                    case "testcase" -> {
                        cls = xml.getAttributeValue(null, "classname");
                        if (cls == null) cls = "";
                        if (cls.endsWith(suffix)) cls = cls.substring(0, cls.length() - suffix.length());
                        name = gradleName(cls, xml.getAttributeValue(null, "name"));
                        state = "SUCCESS";
                    }
                    case "failure", "error" -> state = "FAILURE";
                    case "skipped" -> state = "SKIPPED";
                    // One more run of the same test (rerunFailingTestsCount)
                    case "flakyFailure", "flakyError", "rerunFailure", "rerunError" -> results.add(new Result("FAILURE", cls, name));
                    default -> { /* output and properties */ }
                }
            } else if (event == XMLStreamConstants.END_ELEMENT && xml.getLocalName().equals("testcase")) {
                results.add(new Result(state, cls, name));
            }
        }
        var seen = new HashMap<Result, Integer>();
        for (Result r : results) {
            List<String> classes = displayed(r, suite);
            if (classes.isEmpty()) {
                all.add(r);
                continue;
            }
            // Equal names: one result for each class. The witnesses tell if that was wrong
            int nth = seen.merge(new Result(null, r.className(), r.name()), 1, Integer::sum) - 1;
            all.add(new Result(r.state(), classes.get(nth % classes.size()), r.name()));
        }
    }

    /**
     * Surefire 3.5.4 puts the text of {@code @DisplayName} where the class belongs: the classes that can be
     * meant. Empty when the result names a class, or nothing that is known here.
     */
    private List<String> displayed(Result result, String suite) throws IOException {
        if (isClass(result.className())) return List.of();
        if (!displayNames.containsKey(result.className())) displayNames.put(result.className(), classesNamed(result.className()));
        List<String> named = displayNames.get(result.className());
        // The report is that of the outermost class. A nested class can come from a superclass of it
        List<String> own = named.stream().filter(c -> c.equals(suite) || c.startsWith(suite + "$")).toList();
        List<String> found = own.isEmpty() ? named : own;
        if (found.size() < 2) return found;
        String method = constant(result.name().replaceFirst("[(\\[{].*", "").lines().findFirst().orElse(""));
        var declaring = new ArrayList<String>();
        for (String c : found) if (Files.readString(classFile(c), StandardCharsets.ISO_8859_1).contains(method)) declaring.add(c);
        return declaring.isEmpty() ? found : declaring;
    }

    private List<String> classesNamed(String displayName) throws IOException {
        if (displayName.isEmpty() || displayName.length() > 20_000 || !Files.isDirectory(testClasses)) return List.of();
        String text = constant(displayName), annotation = constant("Lorg/junit/jupiter/api/DisplayName;");
        var named = new ArrayList<String>();
        try (var files = Files.walk(testClasses)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).sorted().toList()) {
                String bytes = Files.readString(file, StandardCharsets.ISO_8859_1);
                if (!bytes.contains(annotation) || !bytes.contains(text)) continue;
                String name = testClasses.relativize(file).toString().replace(File.separatorChar, '.');
                named.add(name.substring(0, name.length() - ".class".length()));
            }
        }
        return named;
    }

    private Path classFile(String name) {
        return testClasses.resolve(name.replace('.', '/') + ".class");
    }

    private boolean isClass(String name) {
        try {
            return Files.isRegularFile(classFile(name));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    /** {@code text} as the bytes of a class file have it, one character for each byte. */
    private static String constant(String text) throws IOException {
        var bytes = new ByteArrayOutputStream();
        new DataOutputStream(bytes).writeUTF(text);
        return bytes.toString(StandardCharsets.ISO_8859_1);
    }

    /** The name Gradle gives the same test, which is what {@code axiom snapshot} compares with the witnesses. */
    private static String gradleName(String cls, String name) {
        // Without a name the result is that of the class: its setup or teardown
        return name == null || name.isEmpty() || name.equals(cls) ? "initializationError" : name;
    }
}
