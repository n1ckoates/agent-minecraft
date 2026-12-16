package com.nickoates.agentminecraft.mod;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.*;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;

import org.lwjgl.sdl.SDLVideo;

import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** One private local socket per running game. Only tick() touches game state. */
public final class Bridge {
    private record Request(String[] args, CompletableFuture<JsonObject> response) {}

    private static final BlockingQueue<Request> pending = new ArrayBlockingQueue<>(1);
    private static Path socket;
    private static long tick;
    private static final Map<String, KeyMapping> held = new LinkedHashMap<>();
    private static Sequence active;
    private static Video video;
    private static int lastPort;

    public static void render(Minecraft mc) {
        if (video != null) video.render(mc.gameRenderer.mainRenderTarget());
    }

    private static long quitAt = Long.MAX_VALUE;

    public static void tick(Minecraft mc, Runnable use, Runnable attack) {
        if (socket == null) {
            String location = System.getProperty("agent.socket");
            if (location == null) return;
            // Fail before accepting commands rather than reporting moved members as null.
            Access.require();
            socket = Path.of(location);
            Thread.ofPlatform().daemon().name("agent-minecraft-control").start(Bridge::listen);
        }
        tick++;
        Events.update(mc, tick);
        if (mc.level == null && !Inputs.held().isEmpty()) Inputs.releaseAll(mc);
        if (tick >= quitAt) {
            mc.stop();
            return;
        }
        if (!ready(mc)) releaseAll();
        if (active == null) {
            Request r = pending.poll();
            if (r == null || r.response.isDone()) return;
            try {
                active = new Sequence(r);
            } catch (Exception e) {
                error(r, e);
                return;
            }
        }
        if (active.request.response.isDone()) {
            releaseAll();
            Inputs.releaseAll(mc);
            active = null;
            return;
        }
        if (active.advance(mc, use, attack)) active = null;
    }

    private static void listen() {
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socket));
            while (true) {
                try (var client = server.accept()) {
                    var reader = new BufferedReader(Channels.newReader(client, UTF_8));
                    var writer = Channels.newWriter(client, UTF_8);
                    var r =
                            new Request(
                                    new Gson().fromJson(reader.readLine(), String[].class),
                                    new CompletableFuture<>());
                    try {
                        pending.add(r);
                        r.response.get(r.args[0].equals("batch") ? 130 : 65, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        pending.remove(r);
                        error(r, e);
                    }
                    writer.write(r.response.join().toString() + "\n");
                    writer.flush();
                } catch (Exception e) {
                    System.err.println("Agent request failed: " + e);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void error(Request r, Exception e) {
        JsonObject reply = new JsonObject();
        reply.addProperty("error", e.toString());
        r.response.complete(reply);
    }

    private static int number(String s, int max) {
        int n = Integer.parseInt(s);
        if (n < 1 || n > max) throw new IllegalArgumentException("Expected 1 to " + max);
        return n;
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

    private static JsonObject snapshot(Minecraft mc) {
        JsonObject state = Snapshot.capture(mc);
        state.addProperty("cursor", Events.log.cursor());
        state.add("pointer", Inputs.pointer(mc));
        long flags = SDLVideo.SDL_GetWindowFlags(mc.getWindow().handle());
        state.addProperty("windowHidden", (flags & SDLVideo.SDL_WINDOW_HIDDEN) != 0);
        state.addProperty("windowFocused", (flags & SDLVideo.SDL_WINDOW_INPUT_FOCUS) != 0);
        state.addProperty("ready", ready(mc) && !WorldView.packLoading(mc));
        state.addProperty("menu", menu(mc));
        state.addProperty("tick", tick);
        JsonArray keys = new JsonArray();
        held.keySet().forEach(keys::add);
        state.add("heldKeys", keys);
        return state;
    }

    private static void release(String name) {
        KeyMapping key = held.remove(name);
        if (key != null) key.setDown(false);
    }

    private static void releaseAll() {
        held.values().forEach(k -> k.setDown(false));
        held.clear();
    }

    /**
     * Advance through consecutive actions in one tick. Only explicit waits and timed operations
     * suspend execution. GPU readbacks complete independently of the timeline.
     */
    private static final class Sequence {
        final Request request;
        final long startCursor = Events.log.cursor();
        final Set<String> inheritedButtons = Set.copyOf(Inputs.held());
        boolean connecting, leaving;
        final boolean batch, bail;
        final String[][] steps;
        final List<CompletableFuture<JsonObject>> results = new ArrayList<>();
        final Set<String> inherited = Set.copyOf(held.keySet());
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        int index;
        long due, conditionDeadline;
        String moving;

        Sequence(Request r) {
            request = r;
            batch = r.args[0].equals("batch");
            bail = !batch || Boolean.parseBoolean(r.args[1]);
            steps =
                    batch
                            ? new Gson().fromJson(r.args[2], String[][].class)
                            : new String[][] {r.args};
        }

        boolean advance(Minecraft mc, Runnable use, Runnable attack) {
            while (index < steps.length) {
                try {
                    if (System.nanoTime() > deadline)
                        throw new TimeoutException("Batch exceeded two minutes");
                    var result = execute(steps[index], mc, use, attack);
                    if (result == null) return false;
                    results.add(result);
                } catch (Exception e) {
                    releaseAll();
                    Inputs.releaseAll(mc);
                    JsonObject failure = new JsonObject();
                    failure.addProperty("tick", tick);
                    failure.addProperty("error", e.toString());
                    results.add(CompletableFuture.completedFuture(failure));
                    if (bail || System.nanoTime() > deadline) break;
                }
                index++;
                due = conditionDeadline = 0;
                moving = null;
            }
            if (batch) {
                Inputs.releaseExcept(mc, inheritedButtons);
                for (String name : List.copyOf(held.keySet()))
                    if (!inherited.contains(name)) release(name);
            }
            CompletableFuture.allOf(results.toArray(CompletableFuture[]::new))
                    .whenComplete(
                            (unused, err) -> {
                                if (err != null) {
                                    error(request, new IOException("Client operation failed", err));
                                    return;
                                }
                                if (!batch) {
                                    request.response.complete(results.getFirst().join());
                                    return;
                                }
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
                                request.response.complete(reply);
                            });
            return true;
        }

        private CompletableFuture<JsonObject> execute(
                String[] a, Minecraft mc, Runnable use, Runnable attack) throws Exception {
            if (due != 0) {
                if (tick < due) return null;
                if (moving != null) release(moving);
                return done();
            }
            switch (a[0]) {
                case "snapshot" -> {
                    return CompletableFuture.completedFuture(snapshot(mc));
                }
                case "record" -> {
                    if (a[1].equals("start")) {
                        if (video != null)
                            throw new IllegalStateException(
                                    "Already recording. Run record stop first.");
                        video =
                                new Video(
                                        mc.gameRenderer.mainRenderTarget(),
                                        socket.getParent(),
                                        a[2],
                                        number(a[3], 60),
                                        Boolean.parseBoolean(a[4]));
                        return CompletableFuture.completedFuture(video.status());
                    }
                    if (video == null) throw new IllegalStateException("No active recording");
                    var result = video.stop();
                    video = null;
                    return result;
                }
                case "close" -> {
                    if (video != null)
                        throw new IllegalStateException(
                                "Recording active. Run record stop before close.");
                    releaseAll();
                    quitAt = tick + 2;
                    return done();
                }
                case "screenshot" -> {
                    return capture(mc);
                }
                case "events" -> {
                    if (a.length == 2) Events.log.clear();
                    return response(Events.log.read(a.length == 3 ? Waits.cursor(a[2]) : -1));
                }
                case "block" -> {
                    return response(Waits.block(mc, a, 1));
                }
                case "wait" -> {
                    if (a[1].equals("ticks")) {
                        due = tick + number(a[2], 400);
                        return null;
                    }
                    JsonObject extra = new JsonObject();
                    if (Waits.matches(mc, a, startCursor, extra)) {
                        var state = snapshot(mc);
                        for (var e : extra.entrySet()) state.add(e.getKey(), e.getValue());
                        return response(state);
                    }
                    return pending(mc, a);
                }
                case "keyup" -> {
                    if (a[1].equals("all")) {
                        releaseAll();
                        Inputs.releaseAll(mc);
                    } else {
                        KeyMapping key = Inputs.key(mc, a[1]);
                        for (String name : List.copyOf(held.keySet()))
                            if (held.get(name) == key) release(name);
                    }
                    return done();
                }
                case "disconnect", "connect", "reconnect" -> {
                    boolean join = !a[0].equals("disconnect");
                    if (connecting) {
                        if (ready(mc) && !WorldView.packLoading(mc)) return response(snapshot(mc));
                        return pending(mc, a);
                    }
                    if (a[0].equals("reconnect") && lastPort == 0)
                        throw new IllegalStateException("Connect to a server first");
                    if (!leaving && mc.level != null) {
                        if (a[0].equals("connect"))
                            throw new IllegalStateException("Disconnect before switching servers");
                        releaseAll();
                        Inputs.releaseAll(mc);
                        mc.level.disconnect(Component.literal("Disconnected"));
                        mc.disconnect(new TitleScreen(), false);
                        leaving = true;
                        return null;
                    }
                    if (mc.gui.screen() instanceof DisconnectedScreen)
                        mc.gui.setScreen(new TitleScreen());
                    if (!menu(mc)) {
                        if (leaving || mc.gui.overlay() != null) return pending(mc, a);
                        throw new IllegalStateException("Expected the title screen");
                    }
                    if (!join) return response(snapshot(mc));
                    if (a[0].equals("connect")) lastPort = number(a[1], 65535);
                    String address = "127.0.0.1:" + lastPort;
                    ServerData data = new ServerData("Development", address, ServerData.Type.OTHER);
                    data.setResourcePackStatus(ServerData.ServerPackStatus.ENABLED);
                    ConnectScreen.startConnecting(
                            new TitleScreen(),
                            mc,
                            ServerAddress.parseString(address),
                            data,
                            false,
                            null);
                    connecting = true;
                    return null;
                }
            }
            if (mc.gui.overlay() != null
                    || mc.gui.screen() instanceof LevelLoadingScreen
                    || (mc.level != null && WorldView.packLoading(mc))) return pending(mc, a);
            if (mc.level != null && Set.of("press", "type", "mouse").contains(a[0]))
                return response(Inputs.execute(mc, a));
            if (!ready(mc)) {
                checkConnection(mc);
                throw new IllegalStateException("Not in play. Check snapshot or wait ready.");
            }
            switch (a[0]) {
                case "look-at" -> Snapshot.lookAt(mc, a);
                case "command" -> mc.getConnection().sendCommand(a[1]);
                case "slot" -> mc.player.getInventory().setSelectedSlot(number(a[1], 9) - 1);
                case "look" -> {
                    float yaw = Float.parseFloat(a[1]), pitch = Float.parseFloat(a[2]);
                    if (!Float.isFinite(yaw) || !Float.isFinite(pitch) || Math.abs(pitch) > 90)
                        throw new IllegalArgumentException(
                                "Expected finite yaw and pitch in [-90,90]");
                    mc.player.setYRot(yaw);
                    mc.player.setXRot(pitch);
                }
                case "move", "keydown" -> {
                    KeyMapping key = Inputs.key(mc, a[1]);
                    boolean timed = a[0].equals("move");
                    if (timed) {
                        due = tick + number(a[2], 400);
                        if (!held.containsKey(a[1])) moving = a[1];
                    }
                    if (!held.containsValue(key) && held.putIfAbsent(a[1], key) == null) {
                        key.setDown(true);
                        if (key == mc.options.keyUse) use.run();
                        if (key == mc.options.keyAttack) attack.run();
                    }
                    if (timed) return null;
                }
                case "use" -> {
                    Events.note("input", "action", "use");
                    use.run();
                }
                case "attack" -> {
                    Events.note("input", "action", "attack");
                    attack.run();
                }
                default -> throw new IllegalArgumentException("Unknown action");
            }
            return done();
        }

        private void checkConnection(Minecraft mc) {
            if (mc.gui.screen() instanceof DisconnectedScreen screen) {
                throw new IllegalStateException(
                        "Disconnected: " + screen.getNarrationMessage().getString());
            }
        }

        private CompletableFuture<JsonObject> pending(Minecraft mc, String[] args)
                throws TimeoutException {
            checkConnection(mc);
            if (conditionDeadline == 0)
                conditionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            if (System.nanoTime() > conditionDeadline)
                throw new TimeoutException(
                        "Timed out: "
                                + String.join(" ", args)
                                + " screen="
                                + mc.gui.screen()
                                + " overlay="
                                + mc.gui.overlay());
            return null;
        }
    }

    private static CompletableFuture<JsonObject> response(JsonObject result) {
        result.addProperty("tick", tick);
        return CompletableFuture.completedFuture(result);
    }

    private static CompletableFuture<JsonObject> done() {
        JsonObject reply = new JsonObject();
        reply.addProperty("ok", true);
        reply.addProperty("tick", tick);
        return CompletableFuture.completedFuture(reply);
    }

    private static final java.util.concurrent.atomic.AtomicInteger captures =
            new java.util.concurrent.atomic.AtomicInteger();

    private static CompletableFuture<JsonObject> capture(Minecraft mc) {
        if (captures.get() >= 4)
            throw new IllegalStateException(
                    "Too many outstanding screenshots. Space them out with wait ticks or use"
                            + " record.");
        long frameTick = tick;
        Path dir = socket.getParent();
        var result = new CompletableFuture<JsonObject>();
        captures.incrementAndGet();
        result.whenComplete((value, error) -> captures.decrementAndGet());
        try {
            Screenshot.takeScreenshot(
                    mc.gameRenderer.mainRenderTarget(),
                    image -> {
                        Thread.startVirtualThread(
                                () -> {
                                    JsonObject row = new JsonObject();
                                    row.addProperty("tick", frameTick);
                                    try (image) {
                                        Path file = Files.createTempFile(dir, "frame-", ".png");
                                        image.writeToFile(file);
                                        row.addProperty("file", file.getFileName().toString());
                                    } catch (Exception e) {
                                        row.addProperty("error", e.toString());
                                    }
                                    result.complete(row);
                                });
                    });
        } catch (RuntimeException e) {
            captures.decrementAndGet();
            throw e;
        }
        return result;
    }
}
