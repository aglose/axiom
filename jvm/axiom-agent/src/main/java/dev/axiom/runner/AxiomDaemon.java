package dev.axiom.runner;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 3C Persistent Local Daemon ({@code axiom-daemon}).
 *
 * <p>Keeps the JVM, JIT-compiled Kotlin/Coroutines/JUnit runtime, and per-worker isolated
 * {@code URLClassLoader}s resident in memory across edits (mirroring HomeSafe's {@code scripts/preview}
 * Layoutlib server). Delivers sub-50ms test dispatch latency for local inner-loop development.
 */
public final class AxiomDaemon {

    private AxiomDaemon() {}

    public static void startServer(int port, Path manifestFile, Path goldenFile, int threads) throws Exception {
        AxiomRunner.WarmPool pool = AxiomRunner.createWarmPool(manifestFile, goldenFile, threads);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);

        server.createContext("/health", exchange -> {
            byte[] body = "OK\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
        });

        server.createContext("/run", exchange -> {
            long t0 = System.nanoTime();
            Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
            String testsParam = params.getOrDefault("tests", "");
            boolean reload = "true".equalsIgnoreCase(params.getOrDefault("reload", "false"));
            if (reload) {
                pool.invalidateClassLoaders();
            }
            try {
                // Same forms as `axiom run --tests`, including @file (the daemon is localhost-only)
                List<String> testIds = testsParam.isBlank() ? List.of() : AxiomRunner.parseTestsArg(testsParam);
                AxiomRunner.LAST_UNMATCHED.set(0);
                AxiomRunner.RunSummary summary = pool.execute(testIds);
                // A requested test on no module classpath did not run: the request fails, as `axiom run` does
                int notRun = AxiomRunner.LAST_UNMATCHED.get();
                long totalMs = (System.nanoTime() - t0) / 1_000_000L;
                StringBuilder out = new StringBuilder();
                out.append(String.format("[axiom-daemon] %d tests (%d passed, %d failed)%s | exec=%d ms | rpc=%d ms%n",
                        summary.passed() + summary.failed(), summary.passed(), summary.failed(),
                        summary.skipped() > 0 ? ", " + summary.skipped() + " skipped" : "", summary.execMs(), totalMs));
                if (summary.reconciliation() != null && summary.reconciliation().requested() > 0) {
                    out.append("[axiom-daemon] ").append(summary.reconciliation().describe()).append('\n');
                }
                for (String n : summary.notes()) {
                    out.append("  NOTE: ").append(n).append('\n');
                }
                for (String f : summary.failures()) {
                    out.append("  FAIL: ").append(f).append('\n');
                }
                if (notRun > 0) {
                    out.append(String.format("[axiom-daemon] ERROR: %d requested test(s) are on no module classpath of %s"
                            + " and did not run%n", notRun, manifestFile));
                }
                byte[] bytes = out.toString().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(summary.failed() == 0 && notRun == 0 ? 200 : 500, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
            } catch (Throwable t) {
                byte[] err = ("ERROR: " + t + "\n").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, err.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
            }
        });

        server.createContext("/shutdown", exchange -> {
            byte[] body = "BYE\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
            new Thread(() -> {
                server.stop(0);
                pool.close();
            }).start();
        });

        server.start();
        System.out.printf("[axiom-daemon] Ready on http://127.0.0.1:%d (manifest=%s, threads=%d)%n",
                port, manifestFile, threads);
        System.out.flush();
    }

    public static int sendRunRequest(int port, String testsArg, boolean reload) throws Exception {
        long t0 = System.nanoTime();
        String url = "http://127.0.0.1:" + port + "/run?reload=" + reload
                + "&tests=" + java.net.URLEncoder.encode(testsArg, StandardCharsets.UTF_8);
        // java.net.http.HttpClient sets up TLS even for this: it took far longer than the daemon's answer
        HttpURLConnection http = (HttpURLConnection) URI.create(url).toURL().openConnection(Proxy.NO_PROXY);
        int status = http.getResponseCode();
        String body;
        try (InputStream in = status < 400 ? http.getInputStream() : http.getErrorStream()) {
            body = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        System.out.print(body);
        System.out.printf("[axiom-client] Round-trip: %d ms (HTTP %d)%n", ms, status);
        return status == 200 ? 0 : 1;
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw == null || raw.isBlank()) return map;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                map.put(
                        URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }
}
