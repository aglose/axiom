package dev.axiom.agent;

import dev.axiom.boot.AxiomProbes;
import java.io.File;
import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarFile;

/**
 * JVM {@code -javaagent} entry point.
 *
 * <p>Usage:
 * <pre>
 * -javaagent:/path/to/axiom-agent-all.jar=boot=/path/to/axiom-boot.jar,out=/tmp/witnesses.jsonl,packages=com/example
 * </pre>
 */
public final class AxiomAgent {

    private AxiomAgent() {}

    public static void premain(String agentArgs, Instrumentation inst) {
        Map<String, String> opts = parseArgs(agentArgs);
        String bootPath = opts.get("boot");
        if (bootPath != null && !bootPath.isBlank()) {
            File bootFile = new File(bootPath);
            if (bootFile.isFile()) {
                try {
                    inst.appendToBootstrapClassLoaderSearch(new JarFile(bootFile));
                } catch (Exception e) {
                    System.err.println("[axiom] Failed appending axiom-boot.jar to bootstrap classpath: " + e);
                }
            }
        }

        String outPath = opts.getOrDefault("out", System.getProperty("axiom.witness.out", "axiom-witnesses.jsonl"));
        // {pid}: several processes of one run (apksim's shards, a process restarted after a crash)
        AxiomProbes.configureOutput(Path.of(outPath.replace("{pid}", Long.toString(ProcessHandle.current().pid()))));

        String taskB64 = opts.get("taskB64");
        if (taskB64 != null && !taskB64.isBlank()) {
            try {
                String decoded = new String(
                        java.util.Base64.getUrlDecoder().decode(taskB64),
                        java.nio.charset.StandardCharsets.UTF_8);
                int nl = decoded.indexOf('\n');
                if (nl > 0 && nl < decoded.length() - 1) {
                    AxiomProbes.configureTask(decoded.substring(0, nl), decoded.substring(nl + 1));
                }
            } catch (IllegalArgumentException ignored) {
                // Ignore malformed optional task metadata; snapshot falls back to manifest class indexing.
            }
        }

        List<String> includePrefixes = new ArrayList<>();
        String pkgs = opts.getOrDefault("packages", System.getProperty("axiom.packages", ""));
        if (!pkgs.isBlank()) {
            for (String p : pkgs.split(";|:")) {
                String norm = p.trim().replace('.', '/');
                if (!norm.isEmpty()) {
                    if (!norm.endsWith("/")) norm = norm + "/";
                    includePrefixes.add(norm);
                }
            }
        }

        // class: the build forks one JVM per test class, and every witness keeps what ran before
        // it in the JVM (AxiomProbes.setCumulative). jvm: only the state the recorder follows.
        String isolation = opts.getOrDefault("isolation", System.getProperty("axiom.isolation", "jvm"));
        AxiomProbes.setCumulative("class".equalsIgnoreCase(isolation.trim()));

        AxiomProbes.configureLoads(!"false".equals(opts.get("loads")));

        boolean debug = "true".equalsIgnoreCase(opts.getOrDefault("debug", "false"));
        // Only advertise full class-availability recorder capability (v2) when this agent is active
        // without a package filter that could exclude lookup/scanner helper classes.
        AxiomProbes.configureCaptureVersion(5);
        AxiomProbes.configureRecorderCapability(
                includePrefixes.isEmpty() ? AxiomProbes.RECORDER_CAPABILITY_VERSION : 0);
        // Register as retransform-capable when supported so JVM transformer chaining runs
        // non-retransform-capable agents (such as JaCoCo's CoverageTransformer) first on the
        // original class bytes, preserving JaCoCo's CRC64 class IDs regardless of -javaagent order.
        // Code of downloaded artifacts needs no method probes when each witness also holds what ran
        // before it in the JVM: nothing then depends on following state through library statics.
        ExternalCode external = "class".equalsIgnoreCase(isolation.trim()) && includePrefixes.isEmpty()
                ? ExternalCode.of(opts.get("extB64")) : null;
        if (external != null) AxiomProbes.externalCodeUnprobed();
        AxiomClassTransformer transformer = new AxiomClassTransformer(includePrefixes, debug, opts.get("env"), external);
        AxiomProbes.configureContracts(transformer::contractOf);
        inst.addTransformer(transformer, inst.isRetransformClassesSupported());
        if (includePrefixes.isEmpty()) {
            // Another agent of the build may have loaded classes before this one
            for (Class<?> type : inst.getAllLoadedClasses()) {
                if (!type.isArray() && !type.isPrimitive()) transformer.sawClass(type.getName().replace('.', '/'));
            }
            AxiomProbes.listLoadedClasses();
        }

        // Only isolated, unfiltered captures can attest that an optional ArchUnit dependency
        // stayed dormant. Register the transformer before inspecting already-loaded classes.
        if (includePrefixes.isEmpty() && "class".equalsIgnoreCase(isolation.trim())) {
            for (Class<?> type : inst.getAllLoadedClasses()) {
                if (type.getName().startsWith("com.tngtech.archunit.")) {
                    AxiomProbes.archUnitLoaded();
                    break;
                }
            }
            AxiomProbes.enableArchUnitObservation();
        }

        if (debug) {
            System.err.println("[axiom] Agent active. out=" + outPath + " packages=" + includePrefixes
                    + " isolation=" + isolation);
        }
    }

    private static Map<String, String> parseArgs(String agentArgs) {
        Map<String, String> map = new HashMap<>();
        if (agentArgs == null || agentArgs.isBlank()) {
            return map;
        }
        for (String part : agentArgs.split(",")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                map.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
            }
        }
        return map;
    }
}
