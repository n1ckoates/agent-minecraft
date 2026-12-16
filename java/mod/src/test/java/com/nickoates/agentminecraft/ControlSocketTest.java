package com.nickoates.agentminecraft;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import com.nickoates.agentminecraft.ControlSocket.Request;
import com.nickoates.agentminecraft.Protocol.*;

import org.junit.jupiter.api.*;

import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.concurrent.*;

class ControlSocketTest {
    private Path dir;

    @BeforeEach
    void directory() throws IOException {
        // Unix socket paths are short on macOS.
        dir = Files.createTempDirectory(Path.of("/tmp"), "am-test");
    }

    @AfterEach
    void cleanup() throws IOException {
        try (var files = Files.walk(dir)) {
            files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    /** Answers each request with the command it decoded, as the game thread would. */
    private static void game(BlockingQueue<Request> queue) {
        Thread.ofVirtual()
                .start(
                        () -> {
                            while (true) {
                                try {
                                    Request r = queue.take();
                                    JsonObject reply = new JsonObject();
                                    reply.addProperty("command", Protocol.describe(r.command()));
                                    r.response().complete(reply);
                                } catch (InterruptedException e) {
                                    return;
                                }
                            }
                        });
    }

    private static String send(Path socket, String line) throws IOException {
        try (var channel = SocketChannel.open(UnixDomainSocketAddress.of(socket))) {
            var writer = Channels.newWriter(channel, UTF_8);
            writer.write(line + "\n");
            writer.flush();
            return new BufferedReader(Channels.newReader(channel, UTF_8)).readLine();
        }
    }

    @Test
    void servesTypedAndPositionalRequestsAfterAdvertising() throws Exception {
        var queue = new ArrayBlockingQueue<Request>(1);
        game(queue);
        Path socket = dir.resolve("control.sock");
        var control = new ControlSocket(queue, Duration.ofSeconds(5), Duration.ofSeconds(10));
        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                control.serve(socket);
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        });
        for (int i = 0; i < 100 && !Files.exists(socket); i++) Thread.sleep(20);

        JsonObject marker =
                JsonParser.parseString(Files.readString(dir.resolve(Protocol.MARKER)))
                        .getAsJsonObject();
        assertEquals(Protocol.VERSION, marker.get("protocol").getAsInt());
        assertEquals(ProcessHandle.current().pid(), marker.get("pid").getAsLong());

        assertEquals(
                "{\"command\":\"wait chat hello --new\"}",
                send(
                        socket,
                        "{\"v\":2,\"op\":\"wait\",\"condition\":\"chat\","
                                + "\"value\":\"hello\",\"new\":true}"));
        assertEquals(
                "{\"command\":\"wait chat hello --new\"}",
                send(socket, "[\"wait\",\"chat\",\"hello\",\"--new\"]"));
        assertEquals(
                "{\"error\":\"java.lang.IllegalArgumentException: Expected 1 to 9\"}",
                send(socket, "[\"slot\",\"10\"]"));
        assertTrue(send(socket, "not json").startsWith("{\"error\":"));
        // The connection still serves requests after failures.
        assertEquals("{\"command\":\"snapshot\"}", send(socket, "[\"snapshot\"]"));
    }

    @Test
    void timeoutsAbandonTheRequest() {
        var queue = new ArrayBlockingQueue<Request>(1);
        var control = new ControlSocket(queue, Duration.ofMillis(50), Duration.ofMillis(100));
        assertEquals(
                "{\"error\":\"java.util.concurrent.TimeoutException\"}",
                control.reply("[\"wait\",\"ticks\",\"5\"]"));
        assertTrue(queue.isEmpty());
    }

    @Test
    void lateResultsDoNotReplaceTheTimeout() throws Exception {
        var queue = new ArrayBlockingQueue<Request>(1);
        var control = new ControlSocket(queue, Duration.ofMillis(50), Duration.ofMillis(50));
        var taken = new CompletableFuture<Request>();
        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                taken.complete(queue.take());
                            } catch (InterruptedException e) {
                                taken.completeExceptionally(e);
                            }
                        });
        String reply = control.reply("{\"v\":2,\"op\":\"batch\",\"steps\":[{\"op\":\"use\"}]}");
        assertEquals("{\"error\":\"java.util.concurrent.TimeoutException\"}", reply);
        Request r = taken.get(1, TimeUnit.SECONDS);
        assertInstanceOf(Batch.class, r.command());
        // The game thread sees a completed response and abandons the request.
        assertTrue(r.response().isDone());
        assertFalse(r.response().complete(new JsonObject()));
    }
}
