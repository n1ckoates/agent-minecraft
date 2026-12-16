package com.nickoates.agentminecraft.mod.mixin;

import com.mojang.blaze3d.platform.Window;
import com.nickoates.agentminecraft.mod.Bridge;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MinecraftMixin {
    @Shadow
    private void startUseItem() {
        throw new AssertionError();
    }

    @Shadow
    private boolean startAttack() {
        throw new AssertionError();
    }

    // 26.4 creates its SDL window hidden. Leave the event pump, framebuffer resize
    // and initial render in showWindow intact even for an invisible session.
    @SuppressWarnings("UnusedMethod") // Mixin calls this handler.
    @Redirect(
            method = "showWindow",
            at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/Window;show()V"))
    private void agentMinecraftShow(Window window) {
        if (!Boolean.getBoolean("agent.hidden")) window.show();
    }

    // Mixin calls this handler, which must accept every target argument and the callback.
    @SuppressWarnings({"UnusedMethod", "UnusedVariable"})
    @Inject(method = "tick", at = @At("HEAD"))
    private void agentMinecraftTick(CallbackInfo ci) {
        Bridge.tick((Minecraft) (Object) this, this::startUseItem, this::startAttack);
    }

    // Mixin calls this handler, which must accept every target argument and the callback.
    @SuppressWarnings({"UnusedMethod", "UnusedVariable"})
    @Inject(
            method = "renderFrame",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V"))
    private void agentMinecraftFrame(boolean renderLevel, CallbackInfo ci) {
        Bridge.render((Minecraft) (Object) this);
    }
}
