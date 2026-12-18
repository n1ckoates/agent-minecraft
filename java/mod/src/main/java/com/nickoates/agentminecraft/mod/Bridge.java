package com.nickoates.agentminecraft.mod;

import com.google.gson.*;
import com.nickoates.agentminecraft.ControlSocket;
import com.nickoates.agentminecraft.ControlSocket.Request;
import com.nickoates.agentminecraft.Protocol.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;

/**
 * Schedules requests from the private control socket on the game thread. One request runs at a
 * time. Only tick() touches game state.
 */
public final class Bridge {
    private static final BlockingQueue<Request> pending = new ArrayBlockingQueue<>(1);
    private static Path socket;
    private static Sequence active;
    static long tick;

    /** Frames submitted to the GPU since launch. */
    static long frames;

    static long quitAt = Long.MAX_VALUE;

    public static void render(Minecraft mc) {
        frames++;
        Actions.render(mc);
        LiveView.render(mc);
    }

    static Path directory() {
        return socket.getParent();
    }

    public static void tick(Minecraft mc, Runnable use, Runnable attack) {
        if (socket == null) {
            String location = System.getProperty("agent.socket");
            if (location == null) return;
            // Fail before accepting commands rather than reporting moved members as null.
            Access.require();
            socket = Path.of(location);
            LiveView.start(socket.resolveSibling("view.sock"));
            var control =
                    new ControlSocket(pending, Duration.ofSeconds(65), Duration.ofSeconds(130));
            Thread.ofPlatform()
                    .daemon()
                    .name("agent-minecraft-control")
                    .start(() -> {
                        try {
                            control.serve(socket);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
        }
        tick++;
        Refs.sync(mc);
        Events.update(mc, tick);
        if (mc.level == null && !Inputs.held().isEmpty()) Inputs.releaseAll(mc);
        if (tick >= quitAt) {
            mc.stop();
            return;
        }
        if (!ready(mc)) Actions.releaseAll();
        if (active == null) {
            Request r = pending.poll();
            if (r == null || r.response().isDone()) return;
            active = new Sequence(r);
        }
        // The socket gave up waiting. Abandon the request and its held keys.
        if (active.request.response().isDone()) {
            Actions.releaseAll();
            Inputs.releaseAll(mc);
            active = null;
            return;
        }
        if (active.advance(mc, use, attack)) active = null;
    }

    static boolean ready(Minecraft mc) {
        return mc.gui.overlay() == null
                && mc.gui.screen() == null
                && mc.player != null
                && mc.level != null
                && mc.getConnection() != null;
    }

    static boolean menu(Minecraft mc) {
        return mc.gui.overlay() == null && mc.gui.screen() instanceof TitleScreen;
    }

    /**
     * Advances through consecutive steps in one tick. A batch stops at the first failure unless it
     * continues past failures. It releases the keys and buttons it pressed when it finishes.
     */
    private static final class Sequence {
        final Request request;
        final long startCursor = Events.log.cursor();
        final Set<String> inheritedButtons = Set.copyOf(Inputs.held());
        final Set<String> inherited = Actions.heldKeys();
        final boolean batch, keepGoing;
        final List<Command> steps;
        final List<CompletableFuture<JsonObject>> results = new ArrayList<>();
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        int index;
        Actions.Step step;

        Sequence(Request r) {
            request = r;
            if (r.command() instanceof Batch b) {
                batch = true;
                keepGoing = b.keepGoing();
                steps = b.steps();
            } else {
                batch = false;
                keepGoing = false;
                steps = List.of(r.command());
            }
        }

        boolean advance(Minecraft mc, Runnable use, Runnable attack) {
            while (index < steps.size()) {
                try {
                    if (System.nanoTime() > deadline)
                        throw new TimeoutException("Batch exceeded two minutes");
                    if (step == null) step = new Actions.Step(steps.get(index), startCursor);
                    var result = step.poll(mc, use, attack);
                    if (result == null) return false;
                    results.add(result);
                } catch (Exception e) {
                    Actions.releaseAll();
                    Inputs.releaseAll(mc);
                    JsonObject failure = new JsonObject();
                    failure.addProperty("tick", tick);
                    failure.addProperty("error", e.toString());
                    results.add(CompletableFuture.completedFuture(failure));
                    if (!keepGoing || System.nanoTime() > deadline) break;
                }
                index++;
                step = null;
            }
            if (batch) {
                Inputs.releaseExcept(mc, inheritedButtons);
                for (String name : Actions.heldKeys())
                    if (!inherited.contains(name)) Actions.release(name);
            }
            respond();
            return true;
        }

        // Every outcome, including a failure to build the reply, completes the response, so the
        // final stage has nothing left to report.
        @SuppressWarnings("FutureReturnValueIgnored")
        private void respond() {
            CompletableFuture.allOf(results.toArray(CompletableFuture[]::new))
                    .handle((_, err) -> reply(err))
                    .exceptionally(ControlSocket::error)
                    .thenAccept(request.response()::complete);
        }

        private JsonObject reply(Throwable err) {
            if (err != null)
                return ControlSocket.error(new IOException("Client operation failed", err));
            if (!batch) return results.getFirst().join();
            JsonObject reply = new JsonObject();
            JsonArray rows = new JsonArray();
            boolean ok = true;
            for (var f : results) {
                JsonObject row = f.join();
                rows.add(row);
                ok &= !row.has("error");
            }
            reply.addProperty("ok", ok);
            reply.add("results", rows);
            return reply;
        }
    }
}
