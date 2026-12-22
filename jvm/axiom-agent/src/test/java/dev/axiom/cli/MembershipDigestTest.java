package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MembershipDigestTest {

    /**
     * Annotations can refer to each other in a circle, as kotlin's {@code @Target} and {@code
     * @Retention} do. The digest of a test must not depend on which of them was looked at first.
     */
    @Test
    void annotationsThatReferToEachOtherGiveTheSameDigestEveryTime(@TempDir Path temp) throws Exception {
        Path src = Files.createDirectories(temp.resolve("src"));
        List<String> files = new ArrayList<>();
        String retention = "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) ";
        for (String[] a : new String[][] {{"X", "@Y"}, {"Y", "@Z"}, {"Z", "@X"}}) {
            files.add(Files.writeString(src.resolve(a[0] + ".java"),
                    "package demo; " + retention + a[1] + " public @interface " + a[0] + " {}").toString());
        }
        for (int i = 0; i < 60; i++) {
            files.add(Files.writeString(src.resolve("T" + i + "Test.java"), "package demo; @" + "XYZ".charAt(i % 3)
                    + " public class T" + i + "Test { @org.junit.Test public void t() {} }").toString());
        }
        Path repo = temp.resolve("repo");
        Path classes = Files.createDirectories(repo.resolve("app/build/classes/java/test"));
        String junit = Path.of(org.junit.Test.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        List<String> args = new ArrayList<>(List.of("-proc:none", "-cp", junit, "-d", classes.toString()));
        args.addAll(files);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(new String[0])));
        Path manifest = temp.resolve("classpaths.tsv");
        Files.writeString(manifest, ":app\ttest\t" + repo.resolve("app") + "\t" + classes + File.pathSeparator + junit + "\t\t\n");
        Path witnesses = Files.createDirectories(temp.resolve("witness"));

        List<String> first = null;
        for (int run = 0; run < 15; run++) {
            Path golden = temp.resolve("golden" + run + ".axg");
            AxiomMain.runSnapshot(repo, witnesses, golden, null, null, true, manifest);
            List<String> memberships = Files.readAllLines(golden).stream().filter(l -> l.startsWith("A\tTMEM:")).toList();
            assertFalse(memberships.isEmpty());
            if (first == null) first = memberships;
            assertEquals(first, memberships, "snapshot " + run);
        }
    }
}
