package com.nickoates.agentminecraft;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.JsonObject;

import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.concurrent.*;

/**
 * The private Unix socket of one client. Each connection carries one request line and one reply
 * line. Requests wait in a queue until the game thread completes them, and the reply reports a
 * timeout if it does not complete in time.
 */
public final class ControlSocket {
    public record Request(Protocol.Command command, CompletableFuture<JsonObject> response) {}

    private final BlockingQueue<Request> queue;
    private final Duration timeout, batchTimeout;

    public ControlSocket(BlockingQueue<Request> queue, Duration timeout, Duration batchTimeout) {
        this.queue = queue;
        this.timeout = timeout;
        this.batchTimeout = batchTimeout;
    }

    /** Advertises typed requests, then serves connections one at a time. */
    public void serve(Path socket) throws IOException {
        advertise(socket.getParent());
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socket));
            while (true) {
                try (var client = server.accept()) {
                    var reader = new BufferedReader(Channels.newReader(client, UTF_8));
                    var writer = Channels.newWriter(client, UTF_8);
                    writer.write(reply(reader.readLine()) + "\n");
                    writer.flush();
                } catch (Exception e) {
                    System.err.println("Agent request failed: " + e);
                }
            }
        }
    }

    /** The marker is in place before the socket exists, so the CLI never sees one without it. */
    static void advertise(Path dir) throws IOException {
        JsonObject marker = new JsonObject();
        marker.addProperty("protocol", Protocol.VERSION);
        marker.addProperty("pid", ProcessHandle.current().pid());
        Path temp = Files.createTempFile(dir, "protocol-", ".tmp");
        Files.writeString(temp, marker.toString());
        Files.move(
                temp,
                dir.resolve(Protocol.MARKER),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
    }

    String reply(String line) {
        Request r;
        try {
            r = new Request(Protocol.parse(line), new CompletableFuture<>());
        } catch (RuntimeException e) {
            return error(e).toString();
        }
        try {
            queue.add(r);
            Duration limit = r.command instanceof Protocol.Batch ? batchTimeout : timeout;
            r.response.get(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            // A completed response tells the game thread to abandon the request.
            queue.remove(r);
            r.response.complete(error(e));
        }
        return r.response.join().toString();
    }

    public static JsonObject error(Throwable e) {
        JsonObject reply = new JsonObject();
        reply.addProperty("error", e.toString());
        return reply;
    }
}
