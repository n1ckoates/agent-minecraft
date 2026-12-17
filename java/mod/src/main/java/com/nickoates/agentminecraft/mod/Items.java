package com.nickoates.agentminecraft.mod;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.ResolvableProfile;

/** Item stacks in compact and detailed form. Call only on the game thread. */
final class Items {
    private Items() {}

    /**
     * The facts an agent needs at a glance: the item ID, a count other than 1, a custom name and a
     * model other than the item's own.
     */
    static void compact(JsonObject out, ItemStack stack) {
        String id = id(stack);
        out.addProperty("item", id);
        if (stack.getCount() != 1) out.addProperty("count", stack.getCount());
        if (stack.has(DataComponents.CUSTOM_NAME))
            out.addProperty("name", Snapshot.text(stack.getHoverName()));
        Identifier model = stack.get(DataComponents.ITEM_MODEL);
        if (model != null && !model.toString().equals(id))
            out.addProperty("model", model.toString());
    }

    static JsonObject compact(ItemStack stack) {
        JsonObject out = new JsonObject();
        compact(out, stack);
        return out;
    }

    /** Everything {@code inspect} reports about a stack, including its tooltip as displayed. */
    static void detail(JsonObject out, Minecraft mc, ItemStack stack) {
        String id = id(stack);
        out.addProperty("item", id);
        out.addProperty("count", stack.getCount());
        out.addProperty("maxCount", stack.getMaxStackSize());
        out.addProperty("name", Snapshot.text(stack.getHoverName()));
        Identifier model = stack.get(DataComponents.ITEM_MODEL);
        if (model != null) out.addProperty("model", model.toString());
        if (stack.isDamageableItem()) {
            out.addProperty("damage", stack.getDamageValue());
            out.addProperty("maxDamage", stack.getMaxDamage());
        }
        out.addProperty("rarity", stack.getRarity().name().toLowerCase(Locale.ROOT));
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore != null && !lore.lines().isEmpty()) {
            JsonArray lines = new JsonArray();
            for (Component line : lore.lines()) lines.add(Snapshot.text(line));
            out.add("lore", lines);
        }
        JsonArray tooltip = new JsonArray();
        try {
            Item.TooltipContext context =
                    mc.level == null ? Item.TooltipContext.EMPTY : Item.TooltipContext.of(mc.level);
            for (Component line : stack.getTooltipLines(context, mc.player, TooltipFlag.NORMAL))
                tooltip.add(Snapshot.text(line));
        } catch (RuntimeException failed) {
            // A modded or malformed component can fail to describe itself.
        }
        out.add("tooltip", tooltip);
        addProfile(out, stack.get(DataComponents.PROFILE));
        if (mc.player != null && mc.player.getCooldowns().isOnCooldown(stack)) {
            Identifier group = mc.player.getCooldowns().getCooldownGroup(stack);
            Integer ticks = cooldowns(mc).get(group);
            if (ticks != null) out.addProperty("cooldown", ticks);
        }
    }

    static String id(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    /** Remaining ticks of each item cooldown group, from the player's private cooldown table. */
    static Map<Identifier, Integer> cooldowns(Minecraft mc) {
        Map<Identifier, Integer> out = new LinkedHashMap<>();
        if (mc.player == null) return out;
        Object cooldowns = mc.player.getCooldowns();
        if (!(Access.COOLDOWNS.get(cooldowns) instanceof Map<?, ?> table)
                || !(Access.COOLDOWN_TICK.get(cooldowns) instanceof Integer now)) return out;
        for (var e : table.entrySet()) {
            if (e.getKey() instanceof Identifier group
                    && Access.COOLDOWN_END.get(e.getValue()) instanceof Integer end
                    && end > now) out.put(group, end - now);
        }
        return out;
    }

    static void addProfile(JsonObject out, ResolvableProfile profile) {
        if (profile == null) return;
        addProfile(out, profile.partialProfile());
        profile.skinPatch()
                .body()
                .ifPresent(skin -> {
                    if (!out.has("profile")) out.add("profile", new JsonObject());
                    out.getAsJsonObject("profile").addProperty("skin", skin.id().toString());
                });
    }

    static void addProfile(JsonObject out, GameProfile profile) {
        if (profile == null) return;
        JsonObject value = new JsonObject();
        // An unresolved profile has an empty name or the nil UUID. Leave those out.
        if (profile.name() != null && !profile.name().isEmpty())
            value.addProperty("name", profile.name());
        if (profile.id() != null
                && (profile.id().getMostSignificantBits() | profile.id().getLeastSignificantBits())
                        != 0) {
            value.addProperty("uuid", profile.id().toString());
        }
        if (!value.isEmpty()) out.add("profile", value);
    }
}
