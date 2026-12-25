package dev.ishaanko.worldarchive.storage.git;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.ishaanko.worldarchive.support.Digests;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A Git LFS server that refuses damaged objects as Forgejo does. It can refuse others too, or stop answering uploads
 * while it keeps their connections open.
 */
public final class LfsTestServer implements AutoCloseable {
    public final Set<String> stored = ConcurrentHashMap.newKeySet();
    /** The object of every upload that arrived in full, in order. */
    final List<String> uploads = new CopyOnWriteArrayList<>();
    /** Every object that a client asked about, once per question. */
    public final List<String> named = new CopyOnWriteArrayList<>();
    /** Ends when the server leaves the first request without an answer. */
    public final CountDownLatch waiting = new CountDownLatch(1);
    public final AtomicInteger unanswered = new AtomicInteger();
    private final Map<String, byte[]> contents = new ConcurrentHashMap<>();
    private final Map<String, Integer> refusals = new ConcurrentHashMap<>();
    private final CountDownLatch closed = new CountDownLatch(1);
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;
    private volatile int answers = Integer.MAX_VALUE;
    private volatile boolean silent;
    private final AtomicInteger room = new AtomicInteger(Integer.MAX_VALUE);
    private volatile Duration delay = Duration.ZERO;
    private volatile int damagedAnswer = 422;
    private volatile Optional<Refusal> question = Optional.empty();
    private volatile Refusal repository = new Refusal(404, "Repository not found.");

    private record Refusal(int status, String message) {
    }

    public LfsTestServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/objects/batch", this::batch);
        server.createContext("/object/", this::transfer);
        server.createContext("/world.git/", exchange -> refuse(exchange, repository.status(), repository.message()));
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** What an upload whose bytes do not match its name gets; S3 answers 400. */
    public void answerDamagedWith(int status) {
        damagedAnswer = status;
    }

    /** From now on the answer to every question about the objects. */
    public void refuseQuestions(int status, String message) {
        question = Optional.of(new Refusal(status, message));
    }

    /** What Git itself gets at {@link #url} + "/world.git"; there is never a repository. */
    public void refuseGit(int status, String message) {
        repository = new Refusal(status, message);
    }

    /** Answers the next uploads of this object with HTTP 422, which Git LFS does not report as a failure. */
    public void refuse(String id, int times) {
        refusals.put(id, times);
    }

    /** Takes this many more objects and then answers every upload with HTTP 507. */
    public void fullAfter(int objects) {
        room.set(objects);
    }

    /** What a bad disk of the server can do: it still lists the object, and sends other bytes. */
    public void damage(String id) {
        contents.get(id)[0] ^= 1;
    }

    public void hangAfter(int uploadsFromNow) {
        answers = uploads.size() + uploadsFromNow;
    }

    /** After these uploads, nothing gets an answer, not even a question about objects that are here. */
    public void silentAfter(int uploadsFromNow) {
        hangAfter(uploadsFromNow);
        silent = true;
    }

    /** An upload waits this long for its answer, and its object is not stored before that. */
    void answerAfter(Duration time) {
        delay = time;
    }

    public void recover() {
        answers = Integer.MAX_VALUE;
    }

    private void batch(HttpExchange exchange) throws IOException {
        if (silent && uploads.size() >= answers) {
            waiting.countDown();
            unanswered.incrementAndGet();
            try {
                closed.await();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        if (question.isPresent()) {
            refuse(exchange, question.get().status(), question.get().message());
            return;
        }
        JsonObject request = JsonParser.parseReader(
                new InputStreamReader(exchange.getRequestBody(), StandardCharsets.UTF_8)).getAsJsonObject();
        JsonArray objects = new JsonArray();
        for (JsonElement element : request.getAsJsonArray("objects")) {
            JsonObject object = element.getAsJsonObject();
            String id = object.get("oid").getAsString();
            named.add(id);
            boolean download = request.get("operation").getAsString().equals("download");
            if (stored.contains(id) == download) {
                JsonObject target = new JsonObject();
                target.addProperty("href", url() + "/object/" + id);
                JsonObject actions = new JsonObject();
                actions.add(download ? "download" : "upload", target);
                object.add("actions", actions);
            } else if (download) {
                JsonObject error = new JsonObject();
                error.addProperty("code", 404);
                error.addProperty("message", "Object does not exist");
                object.add("error", error);
            }
            objects.add(object);
        }
        JsonObject response = new JsonObject();
        response.addProperty("transfer", "basic");
        response.add("objects", objects);
        exchange.getResponseHeaders().set("Content-Type", "application/vnd.git-lfs+json");
        reply(exchange, 200, response.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void transfer(HttpExchange exchange) throws IOException {
        byte[] received = exchange.getRequestBody().readAllBytes();
        String id = exchange.getRequestURI().getPath().substring("/object/".length());
        if (exchange.getRequestMethod().equals("GET")) {
            reply(exchange, 200, contents.get(id));
            return;
        }
        if (!Digests.hex(Digests.sha256().digest(received)).equals(id)) {
            // With a message, Git LFS leaves out which object it was.
            refuse(exchange, damagedAnswer, "content does not match");
            return;
        }
        if (refusals.computeIfPresent(id, (_, left) -> left - 1) instanceof Integer left && left >= 0) {
            exchange.sendResponseHeaders(422, -1);
            exchange.close();
            return;
        }
        if (room.getAndDecrement() <= 0) {
            exchange.sendResponseHeaders(507, -1);
            exchange.close();
            return;
        }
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
                contents.put(id, received);
                stored.add(id);
                reply(exchange, 200, new byte[0]);
                return;
            }
            waiting.countDown();
            unanswered.incrementAndGet();
            closed.await();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static void refuse(HttpExchange exchange, int status, String message) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("message", message);
        exchange.getResponseHeaders().set("Content-Type", "application/vnd.git-lfs+json");
        if (status == 401) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"test\"");
        }
        reply(exchange, status, body.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void reply(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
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
