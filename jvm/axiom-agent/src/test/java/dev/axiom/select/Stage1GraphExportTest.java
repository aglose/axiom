package dev.axiom.select;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Stage1GraphExportTest {

    @Test
    void exportedGradleGraphCapturesHiddenConventionPluginEdges(@TempDir Path temp) throws Exception {
        // :app uses a binary convention plugin (no literal `project(":core")` in app/build.gradle.kts!)
        Files.writeString(temp.resolve("settings.gradle.kts"), "include(\":core\", \":app\", \":unrelated\")\n");
        Files.createDirectories(temp.resolve("core/src/main/kotlin/com/demo"));
        Files.createDirectories(temp.resolve("app/src/main/kotlin/com/demo"));
        Files.createDirectories(temp.resolve("unrelated/src/main/kotlin/com/demo"));
        Files.writeString(temp.resolve("core/build.gradle.kts"), "plugins { id(\"my.lib\") }\n");
        Files.writeString(temp.resolve("app/build.gradle.kts"), "plugins { id(\"my.internal.app.convention\") }\n");
        Files.writeString(temp.resolve("unrelated/build.gradle.kts"), "plugins { id(\"my.lib\") }\n");

        // Without exported graph, static scanner cannot see the binary convention plugin edge :app -> :core
        Stage1Selector.WorkspaceGraph staticGraph = Stage1Selector.parseWorkspace(temp);
        assertFalse(staticGraph.modules().get(":core").reverseDeps().contains(":app"));

        // Exported Gradle graph from axiom-graph.init.gradle.kts reveals :app -> :core
        Path graphTsv = temp.resolve("module-graph.tsv");
        Files.writeString(
                graphTsv,
                ":core\t" + temp.resolve("core") + "\t\n"
                        + ":app\t" + temp.resolve("app") + "\t:core\n"
                        + ":unrelated\t" + temp.resolve("unrelated") + "\t\n");

        Stage1Selector.WorkspaceGraph merged = Stage1Selector.parseWorkspace(temp, graphTsv);
        assertTrue(merged.modules().get(":core").reverseDeps().contains(":app"));
        assertFalse(merged.modules().get(":core").reverseDeps().contains(":unrelated"));

        // ABI edit in :core must propagate to :app while still skipping :unrelated!
        Map<String, String> diffs = Map.of(
                "core/src/main/kotlin/com/demo/Api.kt",
                "-public fun fetch(id: Int): String\n+public fun fetch(id: Long): String\n");
        Stage1Selector.Stage1Plan plan = Stage1Selector.plan(temp, merged, null, diffs);
        assertTrue(plan.modulesToCompile().contains(":core"));
        assertTrue(plan.modulesToCompile().contains(":app"));
        assertTrue(plan.modulesSkipped().contains(":unrelated"));
    }
}
