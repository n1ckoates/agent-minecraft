package com.nickoates.agentminecraft.mod.mixin;

import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
abstract class MouseMixin {
    // A client connecting in the background shouldn't take over the user's pointer.
    @SuppressWarnings("UnusedMethod") // Mixin calls this handler.
    @Inject(method = "grabMouse", at = @At("HEAD"), cancellable = true)
    private void agentMinecraftKeepCursor(CallbackInfo ci) {
        if (System.getProperty("agent.socket") != null) ci.cancel();
    }
}
