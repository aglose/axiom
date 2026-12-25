#!/usr/bin/env python3
"""gen-fixture.py <out-dir> [modules=24] [heavy-seconds=0] [parallel-jupiter]

Generates a Gradle multi-module JUnit 4 project to measure Axiom on (scripts/bench/phases.sh):
nothing in it belongs to anybody, so the numbers can be published and reproduced.

Per module mNN (package synth.mNN):
  8 fast classes x 9 tests        (sorting / string work, well under 1 ms each)
  1 medium class x 4 tests        (~40 ms of CPU each)
every 4th module:  1 slow class x 3 tests   (300 ms sleep + ~100 ms CPU each)
every 6th module:  1 memory class x 3 tests (keeps 300/450/600 MB alive for the whole class, plus garbage churn)
every 8th module:  1 class x 1 test that reads src/test/resources/data.txt relative to the working directory
                   (passes only with cwd = module dir, as under Gradle)
module arch:       1 ArchUnit class x 2 tests that imports the JDK (java, javax, jdk.internal) and every
                   module's classes: the heavy class of the suite, alone on its worker under `axiom run`.
                   heavy-seconds adds that much single-threaded CPU work to it, to model the ArchUnit
                   class of a large code base (tens of thousands of classes take a minute and more)

With parallel-jupiter the same tests are JUnit 5 tests, and the classes of a module run at the same time.
"""
import os, sys

out = sys.argv[1]
n_modules = int(sys.argv[2]) if len(sys.argv) > 2 else 24
heavy_seconds = int(sys.argv[3]) if len(sys.argv) > 3 else 0
jupiter = sys.argv[4:] == ["parallel-jupiter"]


def write(path, text):
    if jupiter and path.endswith("Test.java"):
        for old, new in (("import org.junit.Test;", "import org.junit.jupiter.api.Test;"), ("org.junit.Assert.", "org.junit.jupiter.api.Assertions."),
                         ("BeforeClass", "BeforeAll"), ("AfterClass", "AfterAll"), ("org.junit.BeforeAll", "org.junit.jupiter.api.BeforeAll"),
                         ("org.junit.AfterAll", "org.junit.jupiter.api.AfterAll")):
            text = text.replace(old, new)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        f.write(text)


names = ["m%02d" % i for i in range(n_modules)]
write(os.path.join(out, "settings.gradle.kts"),
      'rootProject.name = "synth"\n' + "".join('include(":%s")\n' % n for n in names) + 'include(":arch")\n')
write(os.path.join(out, "gradle.properties"), "org.gradle.parallel=true\norg.gradle.jvmargs=-Xmx1g\n")
write(os.path.join(out, "build.gradle.kts"), '''subprojects {
    apply(plugin = "java-library")
    repositories { mavenCentral() }
    dependencies {
DEPENDENCIES
    }
    extensions.configure<JavaPluginExtension> {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    tasks.withType<Test>().configureEach {
        maxHeapSize = "1g"
PLATFORM    }
}
'''.replace("DEPENDENCIES", '''        "testImplementation"("org.junit.jupiter:junit-jupiter:5.11.3")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher:1.11.3")''' if jupiter
           else '''        "testImplementation"("junit:junit:4.13.2")''')
   .replace("PLATFORM", '''        useJUnitPlatform()
        systemProperty("junit.jupiter.execution.parallel.enabled", "true")
        systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "concurrent")
''' if jupiter else ""))

total = 0
for i, n in enumerate(names):
    pkg = "synth." + n
    base = os.path.join(out, n)
    write(os.path.join(base, "src/main/java/synth", n, "Lib.java"), '''package %s;

import java.util.Arrays;

public final class Lib {
    private Lib() {}

    public static int[] sorted(int size, long seed) {
        int[] a = new int[size];
        long x = seed * 6364136223846793005L + 1442695040888963407L;
        for (int k = 0; k < size; k++) {
            x = x * 6364136223846793005L + 1442695040888963407L;
            a[k] = (int) (x >>> 33);
        }
        Arrays.sort(a);
        return a;
    }

    public static String join(int count, String part) {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < count; k++) sb.append(part).append(k % 10);
        return sb.toString();
    }

    /** Burns roughly {@code millis} ms of CPU and returns a checksum. */
    public static long spin(long millis) {
        long end = System.nanoTime() + millis * 1_000_000L;
        long h = 1125899906842597L;
        while (System.nanoTime() < end) {
            for (int k = 0; k < 20_000; k++) h = 31 * h + (h >>> 7) + k;
        }
        return h;
    }
}
'''.replace("%s", pkg, 1))
    for c in range(8):
        tests = []
        for t in range(9):
            if t % 3 == 0:
                body = "int[] a = Lib.sorted(%d, %dL);\n        for (int k = 1; k < a.length; k++) assertTrue(a[k - 1] <= a[k]);" % (500 + 200 * t + 50 * c, i * 100 + c * 10 + t)
            elif t % 3 == 1:
                body = 'String s = Lib.join(%d, "ab");\n        assertEquals(%d, s.length());' % (100 + 10 * t + c, 3 * (100 + 10 * t + c))
            else:
                body = "java.util.Map<Integer, String> m = new java.util.HashMap<>();\n        for (int k = 0; k < %d; k++) m.put(k, \"v\" + k);\n        assertEquals(\"v7\", m.get(7));" % (300 + 100 * c + t)
            tests.append("    @Test\n    public void fast%d() {\n        %s\n    }\n" % (t, body))
        write(os.path.join(base, "src/test/java/synth", n, "Fast%dTest.java" % c),
              "package %s;\n\nimport static org.junit.Assert.*;\n\nimport org.junit.Test;\n\npublic class Fast%dTest {\n%s}\n" % (pkg, c, "\n".join(tests)))
        total += 9
    tests = "\n".join("    @Test\n    public void medium%d() {\n        assertTrue(Lib.spin(40) != 0L);\n    }\n" % t for t in range(4))
    write(os.path.join(base, "src/test/java/synth", n, "MediumTest.java"),
          "package %s;\n\nimport static org.junit.Assert.*;\n\nimport org.junit.Test;\n\npublic class MediumTest {\n%s}\n" % (pkg, tests))
    total += 4
    if i % 4 == 0:
        tests = "\n".join("    @Test\n    public void slow%d() throws Exception {\n        Thread.sleep(300);\n        assertTrue(Lib.spin(100) != 0L);\n    }\n" % t for t in range(3))
        write(os.path.join(base, "src/test/java/synth", n, "SlowTest.java"),
              "package %s;\n\nimport static org.junit.Assert.*;\n\nimport org.junit.Test;\n\npublic class SlowTest {\n%s}\n" % (pkg, tests))
        total += 3
    if i % 6 == 0:
        mb = [300, 450, 600][(i // 6) % 3]
        write(os.path.join(base, "src/test/java/synth", n, "MemoryTest.java"), '''package %s;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/** Keeps %d MB alive from @BeforeClass to @AfterClass; each test adds short-lived garbage. */
public class MemoryTest {
    private static final int BLOCK = 256 * 1024;
    private static List<byte[]> retained;

    @BeforeClass
    public static void fill() {
        retained = new ArrayList<>();
        for (int k = 0; k < %d * 4; k++) {
            byte[] b = new byte[BLOCK];
            for (int p = 0; p < BLOCK; p += 4096) b[p] = (byte) k;
            retained.add(b);
        }
    }

    @AfterClass
    public static void release() {
        retained = null;
    }

    private static long churn(int megabytes) {
        long sum = 0;
        for (int k = 0; k < megabytes * 4; k++) {
            byte[] b = new byte[BLOCK];
            b[k %% BLOCK] = 1;
            sum += b[k %% BLOCK] + retained.get(k %% retained.size())[0];
        }
        return sum;
    }

    @Test
    public void churnA() {
        assertTrue(churn(400) != Long.MIN_VALUE);
        assertEquals(%d * 4, retained.size());
    }

    @Test
    public void churnB() {
        assertTrue(churn(400) != Long.MIN_VALUE);
        assertTrue(Lib.spin(150) != 0L);
    }

    @Test
    public void churnC() {
        assertTrue(churn(200) != Long.MIN_VALUE);
    }
}
''' % (pkg, mb, mb, mb))
        total += 3
    if i % 8 == 0:
        write(os.path.join(base, "src/test/resources/data.txt"), "module=%s\n" % n)
        write(os.path.join(base, "src/test/java/synth", n, "CwdTest.java"), '''package %s;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

public class CwdTest {
    @Test
    public void readsFileRelativeToModuleDir() throws Exception {
        Path p = Path.of("src/test/resources/data.txt");
        assertTrue(Files.isRegularFile(p));
        assertEquals("module=%s", Files.readString(p).trim());
    }
}
''' % (pkg, n))
        total += 1

# The heavy class: ArchUnit builds a model of every imported class in its heap
write(os.path.join(out, "arch/build.gradle.kts"), '''dependencies {
    "testImplementation"("com.tngtech.archunit:archunit:1.3.0")
%s}
tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
}
''' % "".join('    "testImplementation"(project(":%s"))\n' % n for n in names))
write(os.path.join(out, "arch/src/test/java/synth/arch/LayerRulesTest.java"), '''package synth.arch;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.Assert.assertTrue;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.BeforeClass;
import org.junit.Test;

public class LayerRulesTest {
    private static JavaClasses classes;

    @BeforeClass
    public static void importClasses() {
        classes = new ClassFileImporter().importPackages(
                "synth", "java", "javax", "jdk.internal");
    }

    @Test
    public void theModulesAreImported() {
        assertTrue(classes.size() > 5000);
        assertTrue(synth.m00.Lib.spin(%dL) != 0L);
    }

    @Test
    public void librariesDoNotDependOnSwing() {
        noClasses().that().resideInAPackage("synth..").should().dependOnClassesThat().resideInAPackage("javax.swing..").check(classes);
    }
}
''' % (heavy_seconds * 1000))
total += 2

print("generated %d modules + arch (heavy class: +%d s), %d tests in %s" % (n_modules, heavy_seconds, total, out))
