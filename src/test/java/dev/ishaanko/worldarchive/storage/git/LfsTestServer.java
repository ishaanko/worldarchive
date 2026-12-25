package dev.ishaanko.worldarchive.storage.git;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** A Git LFS server that can stop answering uploads while it keeps their connections open. */
final class LfsTestServer implements AutoCloseable {
    final Set<String> stored = ConcurrentHashMap.newKeySet();
    /** The object of every upload that arrived in full, in order. */
    final List<String> uploads = new CopyOnWriteArrayList<>();
    private final CountDownLatch closed = new CountDownLatch(1);
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;
    private volatile int answers = Integer.MAX_VALUE;
    private volatile Duration delay = Duration.ZERO;

    LfsTestServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/objects/batch", this::batch);
        server.createContext("/object/", this::upload);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void hangAfter(int uploadsFromNow) {
        answers = uploads.size() + uploadsFromNow;
    }

    /** An upload waits this long for its answer, and its object is not stored before that. */
    void answerAfter(Duration time) {
        delay = time;
    }

    void recover() {
        answers = Integer.MAX_VALUE;
    }

    private void batch(HttpExchange exchange) throws IOException {
        JsonObject request = JsonParser.parseReader(
                new InputStreamReader(exchange.getRequestBody(), StandardCharsets.UTF_8)).getAsJsonObject();
        JsonArray objects = new JsonArray();
        for (JsonElement element : request.getAsJsonArray("objects")) {
            JsonObject object = element.getAsJsonObject();
            String id = object.get("oid").getAsString();
            if (!stored.contains(id)) {
                JsonObject target = new JsonObject();
                target.addProperty("href", url() + "/object/" + id);
                JsonObject actions = new JsonObject();
                actions.add("upload", target);
                object.add("actions", actions);
            }
            objects.add(object);
        }
        JsonObject response = new JsonObject();
        response.addProperty("transfer", "basic");
        response.add("objects", objects);
        exchange.getResponseHeaders().set("Content-Type", "application/vnd.git-lfs+json");
        reply(exchange, response.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void upload(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        String id = exchange.getRequestURI().getPath().substring("/object/".length());
        boolean answered;
        synchronized (this) {
            answered = uploads.size() < answers;
            if (answered) {
                uploads.add(id);
            }
        }
        try {
            if (answered) {
                closed.await(delay.toMillis(), TimeUnit.MILLISECONDS);
                stored.add(id);
                reply(exchange, new byte[0]);
                return;
            }
            closed.await();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static void reply(HttpExchange exchange, byte[] body) throws IOException {
        exchange.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    @Override
    public void close() {
        closed.countDown();
        server.stop(0);
        executor.shutdownNow();
    }
}
