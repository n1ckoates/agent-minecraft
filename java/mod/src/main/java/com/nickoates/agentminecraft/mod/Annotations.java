package com.nickoates.agentminecraft.mod;

import com.google.gson.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/** Project only targets on the active surface. All ref allocation happens on the client thread. */
final class Annotations {
    private Annotations() {}

    static JsonArray labels(Minecraft mc) {
        JsonArray out = new JsonArray();
        if (mc.gui.overlay() != null) return out;
        if (mc.gui.screen() != null) {
            double width = mc.getWindow().getGuiScaledWidth(),
                    height = mc.getWindow().getGuiScaledHeight();
            for (var widget : Refs.visibleWidgets(mc.gui.screen())) {
                if (widget instanceof SlotWidget sw && !sw.slot().isActive()) continue;
                if (!Targeting.actionable(mc, widget)) continue;
                add(
                        out,
                        Refs.widget(mc, widget),
                        (widget.getX() + widget.getWidth() / 2) / width,
                        (widget.getY() + widget.getHeight() / 2) / height,
                        widget.getWidth() / width);
            }
        } else {
            JsonObject snapshot = Snapshot.capture(mc);
            if (mc.hitResult instanceof BlockHitResult hit
                    && hit.getType() == HitResult.Type.BLOCK
                    && mc.player != null) {
                add(out, Refs.block(mc, hit.getBlockPos()), 0.5, 0.5, 0);
            }
            if (snapshot.has("entities"))
                for (var value : snapshot.getAsJsonArray("entities")) {
                    var row = value.getAsJsonObject();
                    if (!row.has("ref") || !row.has("screen") || !row.get("visible").getAsBoolean())
                        continue;
                    var point = row.getAsJsonObject("screen");
                    add(
                            out,
                            row.get("ref").getAsString(),
                            point.get("x").getAsDouble(),
                            point.get("y").getAsDouble(),
                            0);
                }
        }
        return out;
    }

    private static void add(JsonArray out, String ref, double x, double y, double width) {
        if (x < 0 || x > 1 || y < 0 || y > 1) return;
        var row = new JsonObject();
        row.addProperty("ref", ref);
        row.addProperty("x", x);
        row.addProperty("y", y);
        if (width > 0) row.addProperty("width", width);
        out.add(row);
    }
}
