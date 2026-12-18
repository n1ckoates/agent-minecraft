package com.nickoates.agentminecraft.mod;

import com.google.gson.*;
import com.nickoates.agentminecraft.Protocol;
import com.nickoates.agentminecraft.Protocol.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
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
import net.minecraft.world.phys.Vec3;
import org.lwjgl.sdl.SDLVideo;

/** Runs single commands against the game. Called only from the game thread. */
final class Actions {
    private static final Map<String, KeyMapping> held = new LinkedHashMap<>();
    private static final AtomicInteger captures = new AtomicInteger();
    private static Video video;
    private static int lastPort;

    private Actions() {}

    static void render(Minecraft mc) {
        if (video != null) video.render(mc.gameRenderer.mainRenderTarget());
    }

    static Set<String> heldKeys() {
        return Set.copyOf(held.keySet());
    }

    static void release(String name) {
        KeyMapping key = held.remove(name);
        if (key != null) key.setDown(false);
    }

    static void releaseAll() {
        held.values().forEach(k -> k.setDown(false));
        held.clear();
    }

    /** Client status first, then the game state, then input and window state. */
    static JsonObject snapshot(Minecraft mc) {
        JsonObject state = new JsonObject();
        state.addProperty("tick", Bridge.tick);
        state.addProperty("cursor", Events.log.cursor());
        state.addProperty("ready", Bridge.ready(mc) && !WorldView.packLoading(mc));
        state.addProperty("menu", Bridge.menu(mc));
        Snapshot.capture(mc).entrySet().forEach(e -> state.add(e.getKey(), e.getValue()));
        state.add("pointer", Inputs.pointer(mc));
        JsonArray keys = new JsonArray();
        held.keySet().forEach(keys::add);
        state.add("heldKeys", keys);
        long flags = SDLVideo.SDL_GetWindowFlags(mc.getWindow().handle());
        JsonObject window = new JsonObject();
        window.addProperty("hidden", (flags & SDLVideo.SDL_WINDOW_HIDDEN) != 0);
        window.addProperty("focused", (flags & SDLVideo.SDL_WINDOW_INPUT_FOCUS) != 0);
        state.add("window", window);
        return state;
    }

    /**
     * One command across ticks. {@link #poll} returns null until the command has a result. Only
     * explicit waits and timed operations take more than one tick. GPU readbacks complete
     * independently of the timeline.
     */
    static final class Step {
        private final Command command;
        private final long startCursor;
        private boolean connecting, leaving;
        private long due, conditionDeadline;
        private String moving;
        private Waits waiting;
        private long captureAfter = -1;
        private Targeting.Aim aiming;
        private JsonElement previous;
        private BooleanSupplier settled;

        Step(Command command, long startCursor) {
            this.command = command;
            this.startCursor = startCursor;
        }

        CompletableFuture<JsonObject> poll(Minecraft mc, Runnable use, Runnable attack)
                throws Exception {
            if (due != 0) {
                if (Bridge.tick < due) return null;
                if (moving != null) release(moving);
                return done();
            }
            switch (command) {
                case Invalid c -> throw c.error();
                case Scan c -> {
                    return response(BlockScan.read(mc, c));
                }
                case Protocol.Snapshot c -> {
                    return CompletableFuture.completedFuture(snapshot(mc));
                }
                case StartRecording c -> {
                    if (video != null)
                        throw new IllegalStateException(
                                "Already recording. Run record stop first.");
                    video =
                            new Video(
                                    mc.gameRenderer.mainRenderTarget(),
                                    Bridge.directory(),
                                    c.path(),
                                    c.fps(),
                                    c.contactSheet());
                    return CompletableFuture.completedFuture(video.status());
                }
                case StopRecording c -> {
                    if (video == null) throw new IllegalStateException("No active recording");
                    var result = video.stop();
                    video = null;
                    return result;
                }
                case Close c -> {
                    if (video != null)
                        throw new IllegalStateException(
                                "Recording active. Run record stop before close.");
                    releaseAll();
                    Bridge.quitAt = Bridge.tick + 2;
                    return done();
                }
                case Protocol.Screenshot c -> {
                    if (c.annotate()) {
                        if (captureAfter < 0) captureAfter = Bridge.frames;
                        if (Bridge.frames == captureAfter) return pending(mc);
                    }
                    return capture(mc, c.annotate());
                }
                case Protocol.Events c -> {
                    if (c.clear()) Events.log.clear();
                    return response(Events.log.read(c.since()));
                }
                case InspectBlock c -> {
                    return response(Inspect.block(mc, c.x(), c.y(), c.z()));
                }
                case InspectRef c -> {
                    return response(Inspect.ref(mc, c.ref()));
                }
                case WaitTicks c -> {
                    due = Bridge.tick + c.ticks();
                    return null;
                }
                case WaitFor _, WaitBlock _, WaitPosition _, WaitFrame _, WaitEvent _ -> {
                    if (waiting == null) waiting = new Waits(command, startCursor);
                    JsonObject reply = waiting.poll(mc);
                    if (reply != null) return CompletableFuture.completedFuture(reply);
                    return pending(mc);
                }
                case KeyUp c -> {
                    if (c.key().equals("all")) {
                        releaseAll();
                        Inputs.releaseAll(mc);
                    } else {
                        releaseMapping(Inputs.key(mc, c.key()));
                    }
                    return done();
                }
                case Connect _, Reconnect _, Disconnect _ -> {
                    return join(mc);
                }
                case ListOptions c -> {
                    return response(Settings.list(mc));
                }
                case SetOption c -> {
                    if (settled == null) {
                        previous = Settings.value(mc, c.name());
                        settled = Settings.set(mc, c.name(), c.value(), video != null);
                    }
                    if (!settled.getAsBoolean()) return pending(mc);
                    JsonObject reply = new JsonObject();
                    reply.addProperty("name", c.name());
                    reply.add("value", Settings.value(mc, c.name()));
                    reply.add("previous", previous);
                    return ack(reply);
                }
                default -> {}
            }
            if (mc.gui.overlay() != null
                    || mc.gui.screen() instanceof LevelLoadingScreen
                    || (mc.level != null && WorldView.packLoading(mc))) return pending(mc);
            if (command instanceof GuiAction gui) {
                Targeting.gui(mc, gui);
                return done();
            }
            if (mc.level != null) {
                switch (command) {
                    case Press c -> {
                        return ack(Inputs.execute(mc, new String[] {"press", c.key()}));
                    }
                    case Type c -> {
                        return ack(Inputs.execute(mc, new String[] {"type", c.text()}));
                    }
                    case Mouse c -> {
                        List<String> args = new ArrayList<>(c.args());
                        args.addFirst("mouse");
                        return ack(Inputs.execute(mc, args.toArray(String[]::new)));
                    }
                    default -> {}
                }
            }
            if (!Bridge.ready(mc)) {
                checkConnection(mc);
                throw new IllegalStateException("Not in play. Check snapshot or wait ready.");
            }
            switch (command) {
                case LookAt c -> WorldView.lookAt(mc, new Vec3(c.x(), c.y(), c.z()));
                case Target c -> {
                    switch (c.op()) {
                        case "slot" ->
                                mc.player
                                        .getInventory()
                                        .setSelectedSlot(Refs.hotbar(mc, c.ref()) - 1);
                        case "look-at" ->
                                WorldView.lookAt(mc, Targeting.center(mc, c.ref(), false));
                        case "use", "attack" -> {
                            if (aiming == null) aiming = new Targeting.Aim();
                            if (!aiming.ready(mc, c.ref())) return pending(mc);
                            Events.note("input", "action", c.op());
                            if (c.op().equals("use")) use.run();
                            else attack.run();
                        }
                        default -> throw new IllegalArgumentException("Unexpected target action");
                    }
                }
                case ServerCommand c -> mc.getConnection().sendCommand(c.text());
                case Slot c -> mc.player.getInventory().setSelectedSlot(c.slot() - 1);
                case Look c -> {
                    mc.player.setYRot(c.yaw());
                    mc.player.setXRot(c.pitch());
                }
                case Move c -> {
                    due = Bridge.tick + c.ticks();
                    if (!held.containsKey(c.key())) moving = c.key();
                    hold(mc, c.key(), use, attack);
                    return null;
                }
                case KeyDown c -> hold(mc, c.key(), use, attack);
                case Use c -> {
                    Events.note("input", "action", "use");
                    use.run();
                }
                case Attack c -> {
                    Events.note("input", "action", "attack");
                    attack.run();
                }
                default -> throw new IllegalArgumentException("Unknown action");
            }
            return done();
        }

        // Each option owns one KeyMapping, so identity names the option.
        @SuppressWarnings("ReferenceEquality")
        private static void releaseMapping(KeyMapping key) {
            for (String name : List.copyOf(held.keySet())) if (held.get(name) == key) release(name);
        }

        // Each option owns one KeyMapping, so identity names the option.
        @SuppressWarnings("ReferenceEquality")
        private static void hold(Minecraft mc, String name, Runnable use, Runnable attack) {
            KeyMapping key = Inputs.key(mc, name);
            if (!held.containsValue(key) && held.putIfAbsent(name, key) == null) {
                key.setDown(true);
                if (key == mc.options.keyUse) use.run();
                if (key == mc.options.keyAttack) attack.run();
            }
        }

        private CompletableFuture<JsonObject> join(Minecraft mc) throws TimeoutException {
            boolean join = !(command instanceof Disconnect);
            if (connecting) {
                if (Bridge.ready(mc) && !WorldView.packLoading(mc)) return response(snapshot(mc));
                return pending(mc);
            }
            if (command instanceof Reconnect && lastPort == 0)
                throw new IllegalStateException("Connect to a server first");
            if (!leaving && mc.level != null) {
                if (command instanceof Connect)
                    throw new IllegalStateException("Disconnect before switching servers");
                releaseAll();
                Inputs.releaseAll(mc);
                mc.level.disconnect(Component.literal("Disconnected"));
                mc.disconnect(new TitleScreen(), false);
                leaving = true;
                return null;
            }
            if (mc.gui.screen() instanceof DisconnectedScreen) mc.gui.setScreen(new TitleScreen());
            if (!Bridge.menu(mc)) {
                if (leaving || mc.gui.overlay() != null) return pending(mc);
                throw new IllegalStateException("Expected the title screen");
            }
            if (!join) return response(snapshot(mc));
            if (command instanceof Connect c) lastPort = c.port();
            String address = "127.0.0.1:" + lastPort;
            ServerData data = new ServerData("Development", address, ServerData.Type.OTHER);
            data.setResourcePackStatus(ServerData.ServerPackStatus.ENABLED);
            ConnectScreen.startConnecting(
                    new TitleScreen(), mc, ServerAddress.parseString(address), data, false, null);
            connecting = true;
            return null;
        }

        private static void checkConnection(Minecraft mc) {
            if (mc.gui.screen() instanceof DisconnectedScreen screen) {
                throw new IllegalStateException(
                        "Disconnected: " + screen.getNarrationMessage().getString());
            }
        }

        private CompletableFuture<JsonObject> pending(Minecraft mc) throws TimeoutException {
            checkConnection(mc);
            if (conditionDeadline == 0) {
                long ms = waiting != null ? Waits.timeout(command) : Protocol.WAIT_TIMEOUT;
                conditionDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
            }
            if (System.nanoTime() > conditionDeadline)
                throw new TimeoutException(
                        "Timed out: "
                                + Protocol.describe(command)
                                + " screen="
                                + mc.gui.screen()
                                + " overlay="
                                + mc.gui.overlay());
            return null;
        }
    }

    static CompletableFuture<JsonObject> response(JsonObject result) {
        result.addProperty("tick", Bridge.tick);
        return CompletableFuture.completedFuture(result);
    }

    static CompletableFuture<JsonObject> ack(JsonObject result) {
        result.addProperty("tick", Bridge.tick);
        result.addProperty("cursor", Events.log.cursor());
        return CompletableFuture.completedFuture(result);
    }

    /** Acknowledges an action with its tick and the event cursor after it. */
    static CompletableFuture<JsonObject> done() {
        JsonObject reply = new JsonObject();
        reply.addProperty("ok", true);
        reply.addProperty("tick", Bridge.tick);
        reply.addProperty("cursor", Events.log.cursor());
        return CompletableFuture.completedFuture(reply);
    }

    private static CompletableFuture<JsonObject> capture(Minecraft mc, boolean annotate) {
        if (captures.get() >= 4)
            throw new IllegalStateException(
                    "Too many outstanding screenshots. Space them out with wait ticks or use"
                            + " record.");
        long frameTick = Bridge.tick, frameCursor = Events.log.cursor();
        JsonArray labels = annotate ? Annotations.labels(mc) : null;
        Path dir = Bridge.directory();
        var result = new CompletableFuture<JsonObject>();
        captures.incrementAndGet();
        try {
            Screenshot.takeScreenshot(
                    mc.gameRenderer.mainRenderTarget(),
                    image -> {
                        Thread.startVirtualThread(() -> {
                            JsonObject row = new JsonObject();
                            row.addProperty("tick", frameTick);
                            row.addProperty("cursor", frameCursor);
                            if (labels != null) row.add("annotations", labels);
                            try (image) {
                                Path file = Files.createTempFile(dir, "frame-", ".png");
                                image.writeToFile(file);
                                row.addProperty("file", file.getFileName().toString());
                            } catch (Exception e) {
                                row.addProperty("error", e.toString());
                            }
                            // Free the slot before the reply can prompt another screenshot.
                            captures.decrementAndGet();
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
