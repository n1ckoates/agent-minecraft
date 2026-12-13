package dev.agentmc.mod;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.*;

import dev.agentmc.Condition;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;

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

    public static void render(Minecraft mc) {
        if (video != null) video.render(mc.gameRenderer.mainRenderTarget());
    }

    private static long quitAt = Long.MAX_VALUE;

    public static void tick(Minecraft mc, Runnable use, Runnable attack) {
        if (socket == null) {
            String location = System.getProperty("agent.socket");
            if (location == null) return;
            socket = Path.of(location);
            Thread.ofPlatform().daemon().name("agent-minecraft-control").start(Bridge::listen);
        }
        tick++;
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
                        r.response.get(r.args[0].equals("batch") ? 130 : 35, TimeUnit.SECONDS);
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

    private static boolean ready(Minecraft mc) {
        return mc.gui.overlay() == null
                && mc.gui.screen() == null
                && mc.player != null
                && mc.level != null
                && mc.getConnection() != null;
    }

    private static boolean menu(Minecraft mc) {
        return mc.gui.overlay() == null && mc.gui.screen() instanceof TitleScreen;
    }

    private static JsonObject snapshot(Minecraft mc) {
        JsonObject state = Snapshot.capture(mc);
        long flags = SDLVideo.SDL_GetWindowFlags(mc.getWindow().handle());
        state.addProperty("windowHidden", (flags & SDLVideo.SDL_WINDOW_HIDDEN) != 0);
        state.addProperty("windowFocused", (flags & SDLVideo.SDL_WINDOW_INPUT_FOCUS) != 0);
        state.addProperty("ready", ready(mc));
        state.addProperty("menu", menu(mc));
        state.addProperty("tick", tick);
        JsonArray keys = new JsonArray();
        held.keySet().forEach(keys::add);
        state.add("heldKeys", keys);
        return state;
    }

    private static KeyMapping key(Minecraft mc, String name) {
        return switch (name) {
            case "forward" -> mc.options.keyUp;
            case "back" -> mc.options.keyDown;
            case "left" -> mc.options.keyLeft;
            case "right" -> mc.options.keyRight;
            case "jump" -> mc.options.keyJump;
            case "sneak" -> mc.options.keyShift;
            case "sprint" -> mc.options.keySprint;
            case "attack" -> mc.options.keyAttack;
            case "use" -> mc.options.keyUse;
            default -> throw new IllegalArgumentException("Unknown key: " + name);
        };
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
                return a[0].equals("use") ? capture(mc) : done();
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
                case "wait" -> {
                    if (a[1].equals("ticks")) {
                        due = tick + number(a[2], 400);
                        return null;
                    }
                    if (conditionDeadline == 0)
                        conditionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                    var state = snapshot(mc);
                    if (Condition.matches(state, a[1], a.length == 3 ? a[2] : ""))
                        return CompletableFuture.completedFuture(state);
                    if (System.nanoTime() > conditionDeadline)
                        throw new TimeoutException("Didn't reach " + String.join(" ", a));
                    return null;
                }
                case "keyup" -> {
                    if (a[1].equals("all")) releaseAll();
                    else {
                        key(mc, a[1]);
                        release(a[1]);
                    }
                    return done();
                }
                case "connect" -> {
                    if (!menu(mc))
                        throw new IllegalStateException(
                                "Connect from title screen. Close and relaunch to switch servers.");
                    String address = "127.0.0.1:" + number(a[1], 65535);
                    ServerData data = new ServerData("Development", address, ServerData.Type.OTHER);
                    data.setResourcePackStatus(ServerData.ServerPackStatus.ENABLED);
                    ConnectScreen.startConnecting(
                            new TitleScreen(),
                            mc,
                            ServerAddress.parseString(address),
                            data,
                            false,
                            null);
                    return done();
                }
            }
            if (!ready(mc))
                throw new IllegalStateException("Not in play. Check snapshot or wait ready.");
            switch (a[0]) {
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
                    KeyMapping key = key(mc, a[1]);
                    boolean timed = a[0].equals("move");
                    if (timed) {
                        if (a[1].equals("use") || a[1].equals("attack"))
                            throw new IllegalArgumentException("Use keydown for mouse buttons");
                        due = tick + number(a[2], 400);
                        if (!held.containsKey(a[1])) moving = a[1];
                    }
                    if (held.putIfAbsent(a[1], key) == null) {
                        key.setDown(true);
                        if (a[1].equals("use")) use.run();
                        if (a[1].equals("attack")) attack.run();
                    }
                    if (timed) return null;
                }
                case "use" -> {
                    if (a.length > 1) due = tick + number(a[1], 400);
                    use.run();
                    if (due != 0) return null;
                }
                case "attack" -> attack.run();
                default -> throw new IllegalArgumentException("Unknown action");
            }
            return done();
        }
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
