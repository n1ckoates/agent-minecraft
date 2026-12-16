package com.nickoates.agentminecraft.mod.mixin;

import com.nickoates.agentminecraft.mod.Events;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.multiplayer.chat.GuiMessage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChatComponent.class)
abstract class ChatMixin {
    // Mixin calls this handler, which must accept every target argument and the callback.
    @SuppressWarnings({"UnusedMethod", "UnusedVariable"})
    @Inject(method = "addMessageToQueue", at = @At("HEAD"))
    private void agentChat(GuiMessage message, CallbackInfo ci) {
        Events.chat(message.content());
    }
}
