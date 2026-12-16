package com.nickoates.agentminecraft.mod;

import com.google.gson.*;

import com.nickoates.agentminecraft.Condition;

import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;

/** Check only the relevant live data each tick. Make the full snapshot once, at success. */
final class Waits {
    private static double number(String text) {
        double n = Double.parseDouble(text);
        if (!Double.isFinite(n)) throw new IllegalArgumentException("Expected a finite number");
        return n;
    }

    static long cursor(String text) {
        long n = Long.parseLong(text);
        if (n < 0) throw new IllegalArgumentException("Negative event cursor");
        return n;
    }

    static JsonObject block(Minecraft mc, String[] a, int i) {
        return Snapshot.block(
                mc, Integer.parseInt(a[i]), Integer.parseInt(a[i + 1]), Integer.parseInt(a[i + 2]));
    }

    static boolean matches(Minecraft mc, String[] a, long start, JsonObject result) {
        String kind = a[1];
        String value = a.length >= 3 ? a[2] : "";
        boolean gone = a.length == 4 && a[3].equals("--gone");
        JsonObject state = new JsonObject();
        switch (kind) {
            case "ready":
                return Bridge.ready(mc) && !WorldView.packLoading(mc);
            case "menu":
                return Bridge.menu(mc);
            case "screen":
                return mc.gui.screen() != null && Snapshot.className(mc.gui.screen()).equals(value);
            case "world":
                return mc.level != null
                        && mc.level.dimension().identifier().toString().equals(value);
            case "pack":
                if (mc.getConnection() == null || mc.gui.overlay() != null) return false;
                var server = WorldView.packs(mc).get("server");
                if (!server.isJsonObject()) return false;
                var entries = server.getAsJsonObject().getAsJsonArray("entries");
                boolean found = false;
                for (var e : entries) {
                    var pack = e.getAsJsonObject();
                    if (pack.has("removalReason")) continue;
                    if (!new JsonPrimitive("active").equals(pack.get("activationStatus")))
                        return false;
                    found = true;
                }
                return found;
            case "item":
                if (mc.player == null || mc.gui.overlay() != null || WorldView.packLoading(mc))
                    return false;
                state.add("hotbar", Snapshot.hotbar(mc.player.getInventory()));
                break;
            case "effect":
                if (mc.level == null) return false;
                state.add("effects", Snapshot.effects(mc));
                break;
            case "entity":
                if (mc.level == null) return false;
                for (Entity e : mc.level.entitiesForRendering()) {
                    if (e != mc.player
                            && !e.isRemoved()
                            && BuiltInRegistries.ENTITY_TYPE
                                    .getKey(e.getType())
                                    .toString()
                                    .equals(value)) return !gone;
                }
                return gone;
            case "block":
                return new JsonPrimitive(a[5]).equals(block(mc, a, 2).get("id"));
            case "position":
                double x = number(a[2]), y = number(a[3]), z = number(a[4]);
                double r = a.length == 7 ? number(a[6]) : 0.5;
                if (r < 0) throw new IllegalArgumentException("Negative radius");
                return mc.player != null && mc.player.distanceToSqr(x, y, z) <= r * r;
            case "chat":
                if (a.length == 3) {
                    state.add("chat", Snapshot.chat(mc.gui.hud.getChat()));
                    break;
                }
            // Fresh chat (including repeated identical lines) is matched by sequence.
            case "sound":
                long since = a.length == 5 ? cursor(a[4]) : a.length == 4 ? start : 0;
                JsonObject row = Events.log.match(since, kind, value);
                if (row == null) return false;
                result.add("matchedEvent", row);
                return true;
            default:
                throw new IllegalArgumentException("Unknown wait condition: " + kind);
        }
        return Condition.matches(state, kind, value) != gone;
    }
}
