package com.nickoates.agentminecraft.mod;

import com.google.gson.*;
import com.nickoates.agentminecraft.Condition;
import com.nickoates.agentminecraft.Protocol.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * One wait across ticks. Each tick checks only the relevant live data. A match returns the tick,
 * the event cursor and the matched event or the fact that satisfied the condition.
 */
final class Waits {
    private final Command wait;
    private final long startCursor;
    private final long startFrame = Bridge.frames;
    private Vec3 last;

    Waits(Command wait, long startCursor) {
        this.wait = wait;
        this.startCursor = startCursor;
    }

    static int timeout(Command wait) {
        return switch (wait) {
            case WaitFor w -> w.timeout();
            case WaitBlock w -> w.timeout();
            case WaitPosition w -> w.timeout();
            case WaitFrame w -> w.timeout();
            case WaitEvent w -> w.timeout();
            default -> throw new IllegalArgumentException("Unknown wait condition");
        };
    }

    /** The reply once the wait matches, otherwise null. */
    JsonObject poll(Minecraft mc) {
        JsonObject out = new JsonObject();
        boolean matched =
                switch (wait) {
                    case WaitBlock w -> {
                        var block = Snapshot.block(mc, w.x(), w.y(), w.z());
                        boolean found = new JsonPrimitive(w.id()).equals(block.get("id"));
                        if (found && !w.gone())
                            out.add("block", Inspect.block(mc, w.x(), w.y(), w.z()));
                        // An unloaded block is neither present nor gone.
                        yield block.has("id") && found != w.gone();
                    }
                    case WaitPosition w -> {
                        double r = w.radius();
                        boolean near =
                                mc.player != null
                                        && mc.player.distanceToSqr(w.x(), w.y(), w.z()) <= r * r;
                        if (near) out.add("position", Snapshot.position(mc.player.position()));
                        yield near;
                    }
                    case WaitFrame w -> {
                        if (Bridge.frames <= startFrame) yield false;
                        out.addProperty("frame", Bridge.frames);
                        yield true;
                    }
                    case WaitEvent w -> {
                        long since = w.since() != null ? w.since() : startCursor;
                        JsonObject row = Events.log.match(since, w.type(), w.value());
                        if (row != null) out.add("event", row);
                        yield row != null;
                    }
                    case WaitFor w -> matches(mc, w, out);
                    default -> throw new IllegalArgumentException("Unknown wait condition");
                };
        if (!matched) return null;
        JsonObject reply = new JsonObject();
        reply.addProperty("ok", true);
        reply.addProperty("tick", Bridge.tick);
        reply.addProperty("cursor", Events.log.cursor());
        for (var e : out.entrySet()) reply.add(e.getKey(), e.getValue());
        return reply;
    }

    private boolean matches(Minecraft mc, WaitFor w, JsonObject out) {
        String value = w.value();
        boolean gone = w.gone();
        return switch (w.condition()) {
            case "crosshair" -> {
                if (!Bridge.ready(mc)
                        || Bridge.frames <= startFrame
                        || !Targeting.matches(mc, value)) yield false;
                out.addProperty("ref", value);
                yield true;
            }
            case "ready" -> Bridge.ready(mc) && !WorldView.packLoading(mc);
            case "menu" -> Bridge.menu(mc);
            case "pack" -> pack(mc);
            case "grounded" -> {
                if (mc.player == null || !mc.player.onGround()) yield false;
                out.add("position", Snapshot.position(mc.player.position()));
                yield true;
            }
            case "stationary" -> {
                // Compare consecutive ticks. Velocity stays nonzero while standing on the ground.
                Vec3 previous = last;
                last = mc.player == null ? null : mc.player.position();
                if (previous == null || last == null || last.distanceToSqr(previous) > 1e-8)
                    yield false;
                out.add("position", Snapshot.position(last));
                yield true;
            }
            case "screen" ->
                    (mc.gui.screen() != null && Snapshot.className(mc.gui.screen()).equals(value))
                            != gone;
            case "world" ->
                    (mc.level != null && mc.level.dimension().identifier().toString().equals(value))
                            != gone;
            case "item" -> {
                if (mc.player == null || mc.gui.overlay() != null || WorldView.packLoading(mc))
                    yield false;
                JsonObject match = null;
                for (var e : Snapshot.hotbar(mc.player.getInventory()))
                    if (Condition.item(e.getAsJsonObject(), value)) {
                        match = e.getAsJsonObject();
                        break;
                    }
                if (match != null && !gone) out.add("item", match);
                yield (match != null) != gone;
            }
            case "effect" -> {
                if (mc.level == null) yield false;
                JsonObject state = new JsonObject();
                state.add("effects", Snapshot.postEffects(mc));
                yield Condition.matches(state, "effect", value) != gone;
            }
            case "entity" -> {
                if (mc.level == null) yield false;
                Entity e = entity(mc, value);
                if (e != null && !gone) {
                    var entity = Snapshot.identity(e);
                    entity.addProperty("ref", Refs.entity(mc, e));
                    out.add("entity", entity);
                }
                yield (e != null) != gone;
            }
            default ->
                    throw new IllegalArgumentException("Unknown wait condition: " + w.condition());
        };
    }

    private static boolean pack(Minecraft mc) {
        if (mc.getConnection() == null || mc.gui.overlay() != null) return false;
        var server = WorldView.serverPacks(mc);
        if (!server.isJsonObject()) return false;
        var entries = server.getAsJsonObject().getAsJsonArray("entries");
        boolean found = false;
        for (var e : entries) {
            var pack = e.getAsJsonObject();
            if (pack.has("removalReason")) continue;
            if (!new JsonPrimitive("active").equals(pack.get("activationStatus"))) return false;
            found = true;
        }
        return found;
    }

    /** The nearest live entity other than the player with type {@code id}. */
    @SuppressWarnings("ReferenceEquality") // Entity.equals only compares network IDs.
    private static Entity entity(Minecraft mc, String id) {
        Entity nearest = null;
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e != mc.player
                    && !e.isRemoved()
                    && BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().equals(id)
                    && (nearest == null
                            || (mc.player != null
                                    && e.distanceToSqr(mc.player)
                                            < nearest.distanceToSqr(mc.player)))) nearest = e;
        }
        return nearest;
    }
}
