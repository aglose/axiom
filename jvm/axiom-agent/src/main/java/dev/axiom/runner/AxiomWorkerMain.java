package dev.axiom.runner;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A worker JVM of {@link AxiomRunner}. It serves ONE Gradle test task and is started the way
 * Gradle starts that task's test JVM: the working directory is the task's working directory,
 * the test runtime classpath is the application class path, and the task's system properties
 * and JVM arguments are on the command line. Tests therefore see the same relative paths,
 * {@code java.class.path}, system class loader and properties as under Gradle.
 *
 * <p>Protocol, one line each way per chunk of work:
 * <pre>
 * coordinator: RUN_CHUNK \t base64(test ids, one per line)
 * worker:      AXIOM_DONE \t base64(one line per class: class \t passed \t failed \t base64(failures) \t base64(notes))
 * </pre>
 * Everything the tests print goes to stderr, so the protocol stream stays clean.
 */
public final class AxiomWorkerMain {

    public static final String PROTO_PREFIX = "AXIOM_DONE\t";

    private AxiomWorkerMain() {}

    public static void main(String[] args) throws Exception {
        // The name of the thread Gradle runs tests on; it shows up in logs, thread dumps and
        // the occasional assertion
        Thread.currentThread().setName("Test worker");
        PrintStream protoOut = System.out;
        System.setOut(System.err);

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        ClassLoader loader = ClassLoader.getSystemClassLoader();
        String line;
        while ((line = in.readLine()) != null) {
            if ("QUIT".equals(line)) {
                break;
            }
            if (!line.startsWith("RUN_CHUNK\t")) {
                continue;
            }
            String testsRaw = unb64(line.substring("RUN_CHUNK\t".length()));

            // Group the requested tests by class, in the order they were sent
            Map<String, List<TestExecution.Requested>> byClass = new LinkedHashMap<>();
            for (String rawId : testsRaw.split("\n")) {
                // Never trim: a Kotlin backtick test name may legitimately end in a space
                if (rawId.isBlank()) continue;
                TestExecution.Requested spec = TestExecution.parse(rawId);
                if (spec != null) {
                    byClass.computeIfAbsent(spec.className(), k -> new ArrayList<>()).add(spec);
                }
            }

            StringBuilder reply = new StringBuilder();
            for (Map.Entry<String, List<TestExecution.Requested>> ce : byClass.entrySet()) {
                Thread.currentThread().setContextClassLoader(loader);
                Thread.currentThread().setName("Test worker");
                TestExecution.ClassResult r = TestExecution.runClass(loader, ce.getKey(), ce.getValue());
                if (reply.length() > 0) reply.append('\n');
                reply.append(ce.getKey()).append('\t')
                        .append(r.passed()).append('\t')
                        .append(r.failed()).append('\t')
                        .append(b64(String.join("\n", flatten(r.failures())))).append('\t')
                        .append(b64(String.join("\n", flatten(r.notes()))));
            }
            // Leading newline prevents native/JNI output lacking a trailing '\n' from prefixing the reply
            protoOut.println();
            protoOut.println(PROTO_PREFIX + b64(reply.toString()));
            protoOut.flush();
        }
        exit();
    }

    /**
     * Ends the JVM the way Gradle ends a test worker: {@code System.exit}, so shutdown hooks
     * run but threads that tests left behind (executors, timers, OkHttp) cannot keep the
     * process alive. Returning from {@code main} would wait for every one of them, and the
     * coordinator would wait with it. A hook that hangs is cut short.
     */
    private static void exit() {
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(2_000L);
            } catch (InterruptedException ignored) {
                // halt anyway
            }
            Runtime.getRuntime().halt(0);
        }, "axiom-worker-exit");
        watchdog.setDaemon(true);
        watchdog.start();
        System.exit(0);
    }

    /** One line per entry: a failure text may span lines (stack traces, multi-line messages). */
    private static List<String> flatten(List<String> entries) {
        List<String> out = new ArrayList<>(entries.size());
        for (String e : entries) {
            out.add(e.replace("\r\n", " | ").replace('\n', ' ').replace('\r', ' '));
        }
        return out;
    }

    static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    static String unb64(String s) {
        if (s == null || s.isBlank()) return "";
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }
}
