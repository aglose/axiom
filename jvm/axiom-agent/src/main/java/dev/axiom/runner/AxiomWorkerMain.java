package dev.axiom.runner;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Persistent isolated forked worker JVM spawned by {@link AxiomRunner} for multi-module,
 * Robolectric, and large-suite runs.
 *
 * <p>Solves the three scaling bottlenecks of in-process multi-module runners:
 * <ol>
 *   <li><b>100% parallel Robolectric:</b> Each worker owns its own {@code System.getProperties()},
 *       {@code user.dir}, and {@code Dispatchers.Main} — zero global {@code SYSPROP_LOCK}.</li>
 *   <li><b>Zero JIT Code Cache exhaustion:</b> Opens at most ONE {@code URLClassLoader} at a time,
 *       closes it immediately after each module chunk, and recycles the worker JVM periodically.</li>
 *   <li><b>Protocol isolation:</b> Redirects {@code System.out} to {@code System.err} so noisy
 *       test logs never corrupt the coordinator protocol on the original stdout stream.</li>
 * </ol>
 */
public final class AxiomWorkerMain {

    public static final String PROTO_PREFIX = "AXIOM_DONE\t";

    private AxiomWorkerMain() {}

    public static void main(String[] args) throws Exception {
        PrintStream protoOut = System.out;
        // Redirect user test System.out -> System.err so protocol lines on protoOut stay 100% clean
        System.setOut(System.err);

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        ClassLoader platformCl = ClassLoader.getPlatformClassLoader();
        String activeModuleId = null;
        URLClassLoader activeCl = null;
        String line;
        while ((line = in.readLine()) != null) {
            if ("QUIT".equals(line)) {
                break;
            }
            if (!line.startsWith("RUN_CHUNK\t")) {
                continue;
            }
            // RUN_CHUNK \t moduleId \t moduleDirB64 \t sysPropsB64 \t cpB64 \t testsB64
            String[] parts = line.split("\t", 6);
            if (parts.length < 6) {
                protoOut.println(PROTO_PREFIX + "0\t1\t" + b64("Malformed RUN_CHUNK command"));
                protoOut.flush();
                continue;
            }
            String moduleId = parts[1];
            String moduleDir = unb64(parts[2]);
            Map<String, String> sysProps = AxiomRunner.decodeSystemProperties(parts[3]);
            String cpRaw = unb64(parts[4]);
            String testsRaw = unb64(parts[5]);

            AtomicInteger passed = new AtomicInteger();
            AtomicInteger failed = new AtomicInteger();
            List<String> failures = Collections.synchronizedList(new ArrayList<>());

            Map<String, String> prevProps = applyPropertiesWithCwd(sysProps, moduleDir);
            ClassLoader prevTccl = Thread.currentThread().getContextClassLoader();
            try {
                // Keep at most ONE live URLClassLoader per worker JVM: reuse across consecutive
                // chunks of the same module, and close immediately when switching modules!
                if (activeCl == null || !moduleId.equals(activeModuleId)) {
                    if (activeCl != null) {
                        try { activeCl.close(); } catch (Throwable ignored) {}
                        activeCl = null;
                    }
                    List<URL> urls = new ArrayList<>();
                    for (String entry : cpRaw.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                        if (entry.isBlank()) continue;
                        File f = new File(entry);
                        if (f.exists()) urls.add(f.toURI().toURL());
                    }
                    activeCl = new URLClassLoader(urls.toArray(new URL[0]), platformCl);
                    activeModuleId = moduleId;
                }
                Thread.currentThread().setContextClassLoader(activeCl);

                // Group requested tests in this chunk by className (preserving order)
                Map<String, List<AxiomRunner.TestSpec>> byClass = new LinkedHashMap<>();
                for (String rawId : testsRaw.split("\n")) {
                    // Never trim: a Kotlin backtick test name may legitimately end in a space
                    if (rawId.isBlank()) continue;
                    AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(rawId, 1_000L);
                    if (spec != null) {
                        byClass.computeIfAbsent(spec.className(), k -> new ArrayList<>()).add(spec);
                    }
                }

                for (Map.Entry<String, List<AxiomRunner.TestSpec>> ce : byClass.entrySet()) {
                    AxiomRunner.executeLoadedClass(
                            activeCl, ce.getKey(), ce.getValue(), passed, failed, failures);
                }
            } catch (Throwable t) {
                failed.incrementAndGet();
                failures.add(moduleId + " -> " + t);
            } finally {
                Thread.currentThread().setContextClassLoader(prevTccl);
                restoreProperties(prevProps);
            }

            String failPayload = failures.isEmpty() ? "" : b64(String.join("\n", failures));
            protoOut.println(PROTO_PREFIX + passed.get() + "\t" + failed.get() + "\t" + failPayload);
            protoOut.flush();
        }
        if (activeCl != null) {
            try { activeCl.close(); } catch (Throwable ignored) {}
        }
    }

    private static Map<String, String> applyPropertiesWithCwd(Map<String, String> sysProps, String moduleDir) {
        Map<String, String> prev = new LinkedHashMap<>();
        if (moduleDir != null && !moduleDir.isBlank()) {
            prev.put("user.dir", System.getProperty("user.dir"));
            System.setProperty("user.dir", moduleDir);
        }
        for (Map.Entry<String, String> e : sysProps.entrySet()) {
            prev.put(e.getKey(), System.getProperty(e.getKey()));
            System.setProperty(e.getKey(), e.getValue());
        }
        return prev;
    }

    private static void restoreProperties(Map<String, String> prev) {
        for (Map.Entry<String, String> e : prev.entrySet()) {
            if (e.getValue() == null) {
                System.clearProperty(e.getKey());
            } else {
                System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    static String unb64(String s) {
        if (s == null || s.isBlank()) return "";
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }
}
