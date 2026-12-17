package com.nickoates.agentminecraft.mod;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.core.BlockPos;

/** Details behind a ref or block position. Call only on the game thread. */
final class Inspect {
    private Inspect() {}

    static JsonObject ref(Minecraft mc, String ref) {
        return switch (Refs.kind(ref)) {
            case 'e' -> Snapshot.inspectEntity(mc, Refs.entity(mc, ref));
            case 'b' -> {
                BlockPos pos = Refs.block(mc, ref);
                yield block(mc, pos.getX(), pos.getY(), pos.getZ());
            }
            case 's' -> slot(mc, ref);
            default -> ScreenView.inspectWidget(mc, Refs.widget(mc, ref));
        };
    }

    /** A player slot also reads without a screen that shows it, and then has no bounds. */
    private static JsonObject slot(Minecraft mc, String ref) {
        int n = Refs.number(ref, 's');
        if (n <= Refs.PLAYER_SLOTS) {
            for (AbstractWidget w : Refs.visibleWidgets(mc.gui.screen()))
                if (w instanceof SlotWidget sw
                        && sw.slot().isActive()
                        && Refs.playerSlot(mc.player, sw.slot()) == n)
                    return ScreenView.inspectWidget(mc, w);
            return ScreenView.inspectPlayerSlot(mc, n);
        }
        return ScreenView.inspectWidget(mc, Refs.widget(mc, ref));
    }

    /** One block with its ref first. Without a world the status explains why there is no ref. */
    static JsonObject block(Minecraft mc, int x, int y, int z) {
        JsonObject block = WorldView.block(mc, x, y, z);
        if (mc.level == null) return block;
        JsonObject out = new JsonObject();
        out.addProperty("ref", Refs.block(mc, new BlockPos(x, y, z)));
        block.entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
        return out;
    }
}
