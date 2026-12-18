package com.nickoates.agentminecraft.mod;

import com.nickoates.agentminecraft.Protocol.GuiAction;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.world.phys.*;

/** Resolve a reference again on each tick. Never substitute a different target. */
final class Targeting {
    private Targeting() {}

    static Vec3 center(Minecraft mc, String ref, boolean checkReach) {
        if (ref.startsWith("@e")) {
            var entity = Refs.entity(mc, ref);
            if (checkReach && !mc.player.isWithinEntityInteractionRange(entity, 0))
                throw unreachable(ref, mc.player.entityInteractionRange());
            return entity.getBoundingBox().getCenter();
        }
        var pos = Refs.block(mc, ref);
        if (checkReach && !mc.player.isWithinBlockInteractionRange(pos, 0))
            throw unreachable(ref, mc.player.blockInteractionRange());
        var shape = mc.level.getBlockState(pos).getShape(mc.level, pos);
        return shape.isEmpty() ? Vec3.atCenterOf(pos) : shape.bounds().move(pos).getCenter();
    }

    private static IllegalStateException unreachable(String ref, double range) {
        return new IllegalStateException(ref + " is out of reach (" + range + " blocks)");
    }

    @SuppressWarnings("ReferenceEquality") // Network IDs may be reused.
    static boolean matches(Minecraft mc, String ref) {
        if (ref.startsWith("@e")) {
            var e = Refs.entity(mc, ref);
            return mc.hitResult instanceof EntityHitResult hit && hit.getEntity() == e;
        }
        var pos = Refs.block(mc, ref);
        return mc.hitResult instanceof BlockHitResult hit
                && hit.getType() == HitResult.Type.BLOCK
                && pos.equals(hit.getBlockPos());
    }

    /** Aim first, then wait for a fresh rendered hit test. Never retry the input itself. */
    static final class Aim {
        private long frame = -1;
        private int attempts;

        boolean ready(Minecraft mc, String ref) {
            if (frame == Bridge.frames) return false;
            var point = center(mc, ref, true);
            if (frame >= 0 && matches(mc, ref)) return true;
            if (++attempts > 5)
                throw new IllegalStateException(
                        "Crosshair missed "
                                + ref
                                + " after aiming. Check for an obstruction or a moving target.");
            WorldView.lookAt(mc, point);
            frame = Bridge.frames;
            return false;
        }
    }

    @SuppressWarnings("ReferenceEquality") // Ignore parent containers and obscured children.
    static boolean actionable(Minecraft mc, AbstractWidget w) {
        int x = w.getX() + w.getWidth() / 2, y = w.getY() + w.getHeight() / 2;
        if (!w.isVisible()
                || !w.isMouseOver(x, y)
                || !w.isActive()
                || x < 0
                || y < 0
                || x >= mc.getWindow().getGuiScaledWidth()
                || y >= mc.getWindow().getGuiScaledHeight()) return false;
        GuiEventListener under = mc.gui.screen();
        while (under instanceof ContainerEventHandler group) {
            var next = group.getChildAt(x, y).orElse(null);
            if (next == null || next == under) break;
            under = next;
        }
        return under == w;
    }

    @SuppressWarnings("ReferenceEquality") // Only dispatch if the same widget receives the click.
    static void gui(Minecraft mc, GuiAction action) {
        var w = Refs.widget(mc, action.ref());
        int x = w.getX() + w.getWidth() / 2, y = w.getY() + w.getHeight() / 2;
        if (!actionable(mc, w))
            throw new IllegalStateException(
                    action.ref() + " is hidden, disabled, covered or outside the screen");
        if (action.op().equals("fill")
                && !(w instanceof EditBox)
                && !(w instanceof MultiLineEditBox))
            throw new IllegalArgumentException("Expected an editable text field");
        Inputs.execute(mc, new String[] {"mouse", "move", "" + x, "" + y});
        if (action.op().equals("hover")) return;
        String button = action.right() ? "right" : "left";
        Inputs.execute(
                mc,
                action.shift()
                        ? new String[] {"mouse", "click", button, "--shift"}
                        : new String[] {"mouse", "click", button});
        if (!action.op().equals("fill")) return;
        if (!w.isFocused() || Refs.widget(mc, action.ref()) != w)
            throw new IllegalStateException("Could not focus " + action.ref());
        if (w instanceof EditBox field) {
            if (!field.canConsumeInput()) throw new IllegalStateException("Field is read-only");
            field.setValue(action.text());
        } else {
            ((MultiLineEditBox) w).setValue(action.text());
        }
        String value =
                w instanceof EditBox box ? box.getValue() : ((MultiLineEditBox) w).getValue();
        if (!value.equals(action.text()))
            throw new IllegalStateException("Field did not accept the requested value");
    }
}
