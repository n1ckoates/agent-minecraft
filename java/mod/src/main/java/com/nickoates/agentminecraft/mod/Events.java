package com.nickoates.agentminecraft.mod;

import com.google.gson.*;
import com.nickoates.agentminecraft.History;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ServerboundResourcePackPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

public final class Events {
    static final History log = new History(2048);
    private static volatile long tick;
    private static Set<String> effects = Set.of();
    private static final Map<Integer, Entity> tracked = new HashMap<>();
    private static String world;

    public static void chat(Component text) {
        JsonObject row = new JsonObject();
        row.addProperty("text", Snapshot.longText(text));
        log.append(tick, "chat", row);
    }

    public static void sound(SoundInstance s, SoundEngine.PlayResult result) {
        JsonObject row = new JsonObject();
        row.addProperty("id", s.getIdentifier().toString());
        row.addProperty("source", s.getSource().getName());
        row.addProperty("result", result.name().toLowerCase(Locale.ROOT));
        row.addProperty("relative", s.isRelative());
        row.add("position", Snapshot.position(new Vec3(s.getX(), s.getY(), s.getZ())));
        // The engine can reject a sound before resolving the underlying sample.
        if (s.getSound() != null) {
            row.add("volume", Snapshot.number(s.getVolume(), 4));
            row.add("pitch", Snapshot.number(s.getPitch(), 4));
        }
        log.append(tick, "sound", row);
    }

    public static void pack(ServerboundResourcePackPacket packet) {
        JsonObject row = new JsonObject();
        row.addProperty("id", packet.id().toString());
        row.addProperty("status", packet.action().name().toLowerCase(Locale.ROOT));
        log.append(tick, "pack", row);
    }

    static void note(String type, String key, String value) {
        JsonObject row = new JsonObject();
        row.addProperty(key, value);
        log.append(tick, type, row);
    }

    private static void entity(String type, Entity e) {
        JsonObject row = new JsonObject();
        row.add("entity", Snapshot.identity(e));
        log.append(tick, type, row);
    }

    // Observe the state after network updates so new entities already have their profiles.
    // Entity.equals only compares network IDs, which a replacement entity can reuse.
    @SuppressWarnings("ReferenceEquality")
    static void update(Minecraft mc, long now) {
        tick = now;
        var level = mc.level;
        String current = level == null ? null : level.dimension().identifier().toString();
        if (!Objects.equals(current, world)) {
            if (world != null) note("world_leave", "id", world);
            if (current != null) note("world_join", "id", current);
            world = current;
        }
        tracked.values()
                .removeIf(e -> {
                    if (level != null && level.getEntity(e.getId()) == e) return false;
                    entity("entity_remove", e);
                    return true;
                });
        if (level != null)
            for (Entity e : level.entitiesForRendering())
                if (tracked.putIfAbsent(e.getId(), e) == null) entity("entity_add", e);
        Set<String> next = new LinkedHashSet<>();
        if (level != null)
            mc.gameRenderer.getAppliedPostEffects().forEach(id -> next.add(id.toString()));
        for (String id : effects) if (!next.contains(id)) note("effect_remove", "id", id);
        for (String id : next) if (!effects.contains(id)) note("effect_add", "id", id);
        effects = next;
    }
}
