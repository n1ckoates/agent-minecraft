package com.nickoates.agentminecraft.mod;

import com.google.gson.*;
import com.nickoates.agentminecraft.Condition;
import com.nickoates.agentminecraft.Protocol.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;

/** Check only the relevant live data each tick. Make the full snapshot once, at success. */
final class Waits {
    static boolean matches(Minecraft mc, Command wait, long start, JsonObject result) {
        return switch (wait) {
            case WaitBlock w -> {
                var block = Snapshot.block(mc, w.x(), w.y(), w.z());
                yield new JsonPrimitive(w.id()).equals(block.get("id"));
            }
            case WaitPosition w -> {
                double r = w.radius();
                yield mc.player != null && mc.player.distanceToSqr(w.x(), w.y(), w.z()) <= r * r;
            }
            case WaitEvent w -> {
                if (w.kind().equals("chat") && w.since() == null && !w.fresh())
                    yield Condition.matches(chat(mc), "chat", w.text());
                // Fresh chat (including repeated identical lines) is matched by sequence.
                long since = w.since() != null ? w.since() : w.fresh() ? start : 0;
                JsonObject row = Events.log.match(since, w.kind(), w.text());
                if (row == null) yield false;
                result.add("matchedEvent", row);
                yield true;
            }
            case WaitFor w -> matches(mc, w.condition(), w.value(), w.gone());
            default -> throw new IllegalArgumentException("Unknown wait condition");
        };
    }

    private static JsonObject chat(Minecraft mc) {
        JsonObject state = new JsonObject();
        state.add("chat", Snapshot.chat(mc.gui.hud.getChat()));
        return state;
    }

    private static boolean matches(Minecraft mc, String kind, String value, boolean gone) {
        JsonObject state = new JsonObject();
        switch (kind) {
            case "ready" -> {
                return Bridge.ready(mc) && !WorldView.packLoading(mc);
            }
            case "menu" -> {
                return Bridge.menu(mc);
            }
            case "screen" -> {
                return mc.gui.screen() != null && Snapshot.className(mc.gui.screen()).equals(value);
            }
            case "world" -> {
                return mc.level != null
                        && mc.level.dimension().identifier().toString().equals(value);
            }
            case "pack" -> {
                return pack(mc);
            }
            case "item" -> {
                if (mc.player == null || mc.gui.overlay() != null || WorldView.packLoading(mc))
                    return false;
                state.add("hotbar", Snapshot.hotbar(mc.player.getInventory()));
            }
            case "effect" -> {
                if (mc.level == null) return false;
                state.add("effects", Snapshot.postEffects(mc));
            }
            case "entity" -> {
                if (mc.level == null) return false;
                return entity(mc, value) != gone;
            }
            default -> throw new IllegalArgumentException("Unknown wait condition: " + kind);
        }
        return Condition.matches(state, kind, value) != gone;
    }

    private static boolean pack(Minecraft mc) {
        if (mc.getConnection() == null || mc.gui.overlay() != null) return false;
        var server = WorldView.packs(mc).get("server");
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

    /** Whether a live entity other than the player has type {@code id}. */
    @SuppressWarnings("ReferenceEquality") // Entity.equals only compares network IDs.
    private static boolean entity(Minecraft mc, String id) {
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e != mc.player
                    && !e.isRemoved()
                    && BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().equals(id))
                return true;
        }
        return false;
    }
}
