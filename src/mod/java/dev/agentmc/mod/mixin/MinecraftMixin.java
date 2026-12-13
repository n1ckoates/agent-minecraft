package dev.agentmc.mod.mixin;

import dev.agentmc.mod.Bridge;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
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

    @Inject(method = "tick", at = @At("HEAD"))
    private void agentMinecraftTick(CallbackInfo ci) {
        Bridge.tick((Minecraft) (Object) this, this::startUseItem, this::startAttack);
    }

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
