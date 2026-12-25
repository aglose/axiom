package dev.axiom.maven;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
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
    /** Reports of earlier executions and builds, with what tells whether they were written again. */
    private final Map<Path, String> before;

    Reports(File dir) throws IOException {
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

    private static void read(InputStream in, String suffix, List<Result> results) throws XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        XMLStreamReader xml = factory.createXMLStreamReader(in);
        String cls = null, name = null, state = null;
        while (xml.hasNext()) {
            int event = xml.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                switch (xml.getLocalName()) {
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
    }

    /** The name Gradle gives the same test, which is what {@code axiom snapshot} compares with the witnesses. */
    private static String gradleName(String cls, String name) {
        // Without a name the result is that of the class: its setup or teardown
        return name == null || name.isEmpty() || name.equals(cls) ? "initializationError" : name;
    }
}
