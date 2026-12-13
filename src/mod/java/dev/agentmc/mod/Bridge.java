package dev.agentmc.mod;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.*;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;

import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.concurrent.*;

/** One private local socket per running game. Only tick() touches game state. */
public final class Bridge {
    private record Request(String[] args, CompletableFuture<JsonObject> response) {}

    private static final BlockingQueue<Request> pending = new ArrayBlockingQueue<>(1);
    private static Path socket;
    private static long tick;
    private static long due;
    private static Runnable delayed;

    public static void tick(Minecraft mc, Runnable use, Runnable attack) {
        if (socket == null) {
            String location = System.getProperty("agent.socket");
            if (location == null) return;
            socket = Path.of(location);
            Thread.ofPlatform().daemon().name("agent-minecraft-control").start(Bridge::listen);
        }
        tick++;
        if (delayed != null) {
            if (tick >= due) {
                Runnable task = delayed;
                delayed = null;
                task.run();
            }
            return;
        }
        Request r = pending.poll();
        if (r == null || r.response.isDone()) return;
        try {
            dispatch(r, mc, use, attack);
        } catch (Exception e) {
            error(r, e);
        }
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
                        r.response.get(30, TimeUnit.SECONDS);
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

    private static void done(Request r) {
        JsonObject reply = new JsonObject();
        reply.addProperty("ok", true);
        reply.addProperty("tick", tick);
        r.response.complete(reply);
    }

    private static int number(String s, int max) {
        int n = Integer.parseInt(s);
        if (n < 1 || n > max) throw new IllegalArgumentException("Expected 1 to " + max);
        return n;
    }

    private static void after(int ticks, Runnable task) {
        due = tick + ticks;
        delayed = task;
    }

    private static void dispatch(Request r, Minecraft mc, Runnable use, Runnable attack) {
        String[] a = r.args;
        boolean free = mc.gui.overlay() == null;
        boolean menu = free && mc.gui.screen() instanceof TitleScreen;
        boolean ready =
                free
                        && mc.gui.screen() == null
                        && mc.level != null
                        && mc.player != null
                        && mc.getConnection() != null;
        switch (a[0]) {
            case "snapshot" -> {
                var state = Snapshot.capture(mc);
                state.addProperty("ready", ready);
                state.addProperty("menu", menu);
                state.addProperty("tick", tick);
                r.response.complete(state);
                return;
            }
            case "close" -> {
                done(r);
                after(2, mc::stop);
                return;
            }
            case "screenshot" -> {
                capture(r, mc);
                return;
            }
            case "wait" -> {
                after(number(a[2], 400), () -> done(r));
                return;
            }
            case "connect" -> {
                if (!menu)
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
                done(r);
                return;
            }
        }
        if (!ready) throw new IllegalStateException("Not in play. Check snapshot or wait ready.");
        switch (a[0]) {
            case "command" -> mc.getConnection().sendCommand(a[1]);
            case "slot" -> mc.player.getInventory().setSelectedSlot(number(a[1], 9) - 1);
            case "look" -> {
                float yaw = Float.parseFloat(a[1]), pitch = Float.parseFloat(a[2]);
                if (!Float.isFinite(yaw) || !Float.isFinite(pitch) || Math.abs(pitch) > 90)
                    throw new IllegalArgumentException("Expected finite yaw and pitch in [-90,90]");
                mc.player.setYRot(yaw);
                mc.player.setXRot(pitch);
            }
            case "move" -> {
                int duration = number(a[2], 400);
                KeyMapping key =
                        switch (a[1]) {
                            case "forward" -> mc.options.keyUp;
                            case "back" -> mc.options.keyDown;
                            case "left" -> mc.options.keyLeft;
                            case "right" -> mc.options.keyRight;
                            case "jump" -> mc.options.keyJump;
                            default -> throw new IllegalArgumentException("Unknown movement");
                        };
                key.setDown(true);
                after(
                        duration,
                        () -> {
                            key.setDown(false);
                            done(r);
                        });
                return;
            }
            case "use" -> {
                int delay = a.length > 1 ? number(a[1], 400) : 0;
                use.run();
                if (delay > 0) {
                    after(delay, () -> capture(r, mc));
                    return;
                }
            }
            case "attack" -> attack.run();
            default -> throw new IllegalArgumentException("Unknown action");
        }
        done(r);
    }

    private static void capture(Request r, Minecraft mc) {
        long frameTick = tick;
        try {
            Screenshot.takeScreenshot(
                    mc.gameRenderer.mainRenderTarget(),
                    image -> {
                        try (image) {
                            Path file = Files.createTempFile(socket.getParent(), "frame-", ".png");
                            image.writeToFile(file);
                            JsonObject result = new JsonObject();
                            result.addProperty("file", file.getFileName().toString());
                            result.addProperty("tick", frameTick);
                            if (!r.response.complete(result)) Files.deleteIfExists(file);
                        } catch (Exception e) {
                            error(r, e);
                        }
                    });
        } catch (Exception e) {
            error(r, e);
        }
    }
}
