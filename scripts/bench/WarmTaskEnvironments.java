import dev.axiom.cli.SelectionProfile;
import dev.axiom.hash.AxiomCanonicalHasher;
import dev.axiom.hash.TaskEnvironments;
import dev.axiom.runner.AxiomRunner;
import com.sun.management.OperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.Locale;

/** Follow-up on the small-cache sample from jvm-prep.py. See docs/jvm-prep-performance.md. */
public class WarmTaskEnvironments {
    public static void main(String[] args) throws Exception {
        Path repo = Path.of(args[0], "sample");
        var rows = AxiomRunner.readManifest(Path.of(args[0], "classpath.tsv"));
        var hashes = AxiomCanonicalHasher.hashRepositoryWithStats(repo, null);
        var cpu = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
        for (int n = 0; n < 12; n++) {
            var stats = new SelectionProfile();
            long start = System.nanoTime();
            long cpuStart = cpu.getProcessCpuTime();
            var manifest = TaskEnvironments.prepareManifestContext(repo, rows);
            var result = TaskEnvironments.computeDetailed(repo, rows, hashes.looseClassByteHashes(),
                    hashes.looseFileByteHashes(), false, manifest, stats);
            long elapsed = System.nanoTime() - start;
            long consumed = cpu.getProcessCpuTime() - cpuStart;
            if (stats.taskModJarCacheHits.get() != 1 || stats.taskLooseHashReuses.get() != 6400) {
                throw new AssertionError("Expected a warm cache and the 32-module fixture");
            }
            if (n >= 4) {
                System.out.printf(Locale.ROOT, "%.2f %.2f %s%n", elapsed / 1e6, consumed / 1e6,
                        result.atoms().hashCode());
            }
        }
    }
}
