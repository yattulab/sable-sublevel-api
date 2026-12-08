package com.yattulab.sablesublevelapi;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yattulab.sablesublevelapi.model.SubLevelData;
import com.yattulab.sablesublevelapi.model.SubLevelModelData;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;

/**
 * HTTP front end on the JDK's built-in server.
 *
 *   GET /sublevels                   all known sub-levels (JSON)
 *   GET /sublevelsLive               the same list as Server-Sent Events, sent when it changes
 *   GET /sublevelModels/{id}         block model of one sub-level (JSON)
 *   GET /sublevelModels/{id}.prbm    the same model as BlueMap PRBM geometry
 *   GET /status                      counters, for monitoring
 *
 * Requests run on virtual threads. A live stream has its own thread that sends
 * the newest list only when it changed, so a slow client only delays itself and
 * nothing piles up in memory.
 */
final class ApiServer {
    private static final long HEARTBEAT_MS = 15_000;
    private static final int MIN_GZIP_BYTES = 512;
    private static final byte[] SSE_DATA = "data: ".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SSE_END = "\n\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SSE_HEARTBEAT = ": keep-alive\n\n".getBytes(StandardCharsets.UTF_8);

    record Settings(String host, int port, long liveIntervalMs, int maxLiveClients,
                    int maxLiveClientsPerIp, boolean trustProxyHeaders, boolean compress, String version) {
    }

    private final Settings settings;
    private final HttpServer http;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final long startedAt = System.currentTimeMillis();
    private volatile boolean running = true;

    private final AtomicInteger liveClients = new AtomicInteger();
    private final Map<String, Integer> liveClientsByAddress = new ConcurrentHashMap<>();
    private final AtomicLong bytesSent = new AtomicLong();
    private final AtomicLong liveEventsSent = new AtomicLong();
    private final AtomicLong liveBytesSent = new AtomicLong();
    private final AtomicLong requests = new AtomicLong();

    // The list object only changes when something changed, so serialize each version once.
    private List<SubLevelData> lastList;
    private byte[] lastJson;
    private byte[] lastJsonGzip;

    ApiServer(Settings settings) throws IOException {
        this.settings = settings;
        http = HttpServer.create(new InetSocketAddress(settings.host(), settings.port()), 0);
        http.setExecutor(threads);
        http.createContext("/sublevels", exact("/sublevels", this::subLevels));
        http.createContext("/sublevelsLive", exact("/sublevelsLive", this::subLevelsLive));
        http.createContext("/sublevelModels/", this::subLevelModel);
        http.createContext("/status", exact("/status", this::status));
        http.start();
    }

    void stop() {
        running = false;
        http.stop(0);
        threads.shutdownNow();
    }

    // ---- endpoints ----

    private void subLevels(HttpExchange exchange) throws IOException {
        boolean gzip = acceptsGzip(exchange);
        byte[][] json = currentListJson();
        sendPrepared(exchange, 200, "application/json; charset=utf-8", gzip ? json[1] : json[0], gzip);
    }

    private void subLevelsLive(HttpExchange exchange) throws IOException {
        String address = clientAddress(exchange);
        // Count first, then check, so concurrent connections can't slip past a limit.
        int total = liveClients.incrementAndGet();
        int fromAddress = liveClientsByAddress.merge(address, 1, Integer::sum);
        if (total > settings.maxLiveClients()) {
            release(address);
            sendJson(exchange, 503, Map.of("error", "too many live connections"));
            return;
        }
        if (fromAddress > settings.maxLiveClientsPerIp()) {
            release(address);
            sendJson(exchange, 429, Map.of("error", "too many live connections from this address"));
            return;
        }

        boolean gzip = acceptsGzip(exchange);
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
            exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
            allowAnyOrigin(exchange);
            if (gzip) exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, 0);

            CountingStream counted = new CountingStream(exchange.getResponseBody());
            // syncFlush: every flush() pushes a complete gzip block, so events arrive right away.
            OutputStream out = gzip ? new GZIPOutputStream(counted, true) : counted;

            List<SubLevelData> sent = null;
            long lastWrite = 0;
            while (running) {
                List<SubLevelData> now = SubLevelTracker.getSubLevels();
                long time = System.currentTimeMillis();
                if (now != sent) {
                    out.write(SSE_DATA);
                    out.write(currentListJson()[0]);
                    out.write(SSE_END);
                    out.flush(); // fails once the client has gone away
                    sent = now;
                    lastWrite = time;
                    liveEventsSent.incrementAndGet();
                } else if (time - lastWrite >= HEARTBEAT_MS) {
                    // Comment line: ignored by EventSource, keeps proxies from closing the stream.
                    out.write(SSE_HEARTBEAT);
                    out.flush();
                    lastWrite = time;
                }
                Thread.sleep(settings.liveIntervalMs());
            }
        } catch (IOException | InterruptedException closed) {
            // client went away or the server is stopping
        } finally {
            release(address);
        }
    }

    private void subLevelModel(HttpExchange exchange) throws IOException {
        requests.incrementAndGet();
        String name = exchange.getRequestURI().getPath().substring("/sublevelModels/".length());
        boolean wantsPrbm = name.endsWith(".prbm");
        if (wantsPrbm || name.endsWith(".json")) {
            name = name.substring(0, name.length() - 5);
        }
        if (name.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "model id is required"));
            return;
        }

        SubLevelModelData model = SubLevelTracker.getModel(name);
        if (model == null) {
            sendJson(exchange, 404, Map.of("error", "model not found"));
            return;
        }
        // A model id is a hash of the model's blocks, so what it points to never changes.
        exchange.getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");

        if (!wantsPrbm) {
            send(exchange, 200, "application/json; charset=utf-8", json(model));
            return;
        }
        if (!SubLevelPrbmRenderer.isReady()) {
            exchange.getResponseHeaders().remove("Cache-Control");
            sendJson(exchange, 503, Map.of("error", "BlueMap is not ready"));
            return;
        }
        byte[] prbm = SubLevelPrbmRenderer.getOrCreate(name, queryParam(exchange, "dimension"));
        if (prbm == null) {
            exchange.getResponseHeaders().remove("Cache-Control");
            sendJson(exchange, 500, Map.of("error", "could not build the model"));
            return;
        }
        send(exchange, 200, "application/octet-stream", prbm);
    }

    private void status(HttpExchange exchange) throws IOException {
        List<SubLevelData> list = SubLevelTracker.getSubLevels();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", settings.version());
        body.put("uptimeSeconds", (System.currentTimeMillis() - startedAt) / 1000);
        body.put("sableAvailable", SubLevelTracker.isSableAvailable());
        body.put("bluemapReady", SubLevelPrbmRenderer.isReady());
        body.put("blockChangeHook", SubLevelChanges.isHookActive());
        body.put("subLevels", list.size());
        body.put("loadedSubLevels", list.stream().filter(s -> s.loaded).count());
        body.put("liveClients", liveClients.get());
        body.put("liveEventsSent", liveEventsSent.get());
        body.put("liveBytesSent", liveBytesSent.get());
        body.put("otherRequests", requests.get());
        body.put("otherBytesSent", bytesSent.get());
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        sendJson(exchange, 200, body);
    }

    // ---- helpers ----

    /** Contexts match by prefix; answer 404 for anything but the exact path. */
    private com.sun.net.httpserver.HttpHandler exact(String path, com.sun.net.httpserver.HttpHandler handler) {
        return exchange -> {
            if (!path.equals(exchange.getRequestURI().getPath())) {
                sendJson(exchange, 404, Map.of("error", "not found"));
                return;
            }
            if (!path.equals("/sublevelsLive")) requests.incrementAndGet();
            handler.handle(exchange);
        };
    }

    /** [plain, gzip] JSON of the current list, rebuilt only when the list changed. */
    private synchronized byte[][] currentListJson() {
        List<SubLevelData> list = SubLevelTracker.getSubLevels();
        if (list != lastList) {
            lastJson = json(list);
            lastJsonGzip = gzip(lastJson);
            lastList = list;
        }
        return new byte[][]{lastJson, lastJsonGzip};
    }

    private void release(String address) {
        liveClients.decrementAndGet();
        // Atomically count down and drop the entry at zero.
        liveClientsByAddress.computeIfPresent(address, (key, count) -> count <= 1 ? null : count - 1);
    }

    private String clientAddress(HttpExchange exchange) {
        if (settings.trustProxyHeaders()) {
            String cf = exchange.getRequestHeaders().getFirst("CF-Connecting-IP");
            if (cf != null && !cf.isBlank()) return cf.trim();
            String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) return forwarded.split(",")[0].trim();
        }
        return exchange.getRemoteAddress().getAddress().getHostAddress();
    }

    private boolean acceptsGzip(HttpExchange exchange) {
        if (!settings.compress()) return false;
        String accept = exchange.getRequestHeaders().getFirst("Accept-Encoding");
        return accept != null && accept.toLowerCase().contains("gzip");
    }

    private static byte[] json(Object value) {
        return Json.GSON.toJson(value).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] gzip(byte[] data) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.max(64, data.length / 4));
        try (GZIPOutputStream out = new GZIPOutputStream(buffer)) {
            out.write(data);
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return buffer.toByteArray();
    }

    private static String queryParam(HttpExchange exchange, String key) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                } catch (IllegalArgumentException malformed) {
                    return null; // e.g. a stray "%"; treat the parameter as missing
                }
            }
        }
        return null;
    }

    private void sendJson(HttpExchange exchange, int status, Object body) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", json(body));
    }

    /** Sends a body, gzipping it when the client accepts gzip and it is worth it. */
    private void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        boolean gzip = body.length >= MIN_GZIP_BYTES && acceptsGzip(exchange);
        sendPrepared(exchange, status, contentType, gzip ? gzip(body) : body, gzip);
    }

    private void sendPrepared(HttpExchange exchange, int status, String contentType,
                              byte[] body, boolean gzipped) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().add("Vary", "Accept-Encoding");
            if (gzipped) exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            allowAnyOrigin(exchange);
            if ("HEAD".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(status, -1);
                return;
            }
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            bytesSent.addAndGet(body.length);
        }
    }

    // The BlueMap page is usually on another host name, so the browser needs CORS.
    private static void allowAnyOrigin(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
    }

    /** Counts what actually goes over the wire (after compression) for /status. */
    private final class CountingStream extends OutputStream {
        private final OutputStream target;

        CountingStream(OutputStream target) {
            this.target = target;
        }

        @Override
        public void write(int b) throws IOException {
            target.write(b);
            liveBytesSent.incrementAndGet();
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            target.write(b, off, len);
            liveBytesSent.addAndGet(len);
        }

        @Override
        public void flush() throws IOException {
            target.flush();
        }

        @Override
        public void close() throws IOException {
            target.close();
        }
    }
}
