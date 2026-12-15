package dev.agentmc.mod.mixin;

import dev.agentmc.mod.Events;

import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEngine;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SoundEngine.class)
abstract class SoundMixin {
    @Inject(method = "play", at = @At("RETURN"))
    private void agentSound(
            SoundInstance sound, CallbackInfoReturnable<SoundEngine.PlayResult> result) {
        Events.sound(sound, result.getReturnValue());
    }
}
