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
        AxiomProbes.configureOutput(Path.of(outPath));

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

        boolean debug = "true".equalsIgnoreCase(opts.getOrDefault("debug", "false"));
        inst.addTransformer(new AxiomClassTransformer(includePrefixes, debug), false);

        if (debug) {
            System.err.println("[axiom] Agent active. out=" + outPath + " packages=" + includePrefixes);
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
