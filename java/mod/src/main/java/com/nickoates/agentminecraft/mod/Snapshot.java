package com.nickoates.agentminecraft.mod;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.chat.GuiMessage;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/**
 * A compact JSON view of what the client currently knows. Call only on the game thread.
 *
 * <p>Each fact has one place. Sections are null when unavailable. Optional fields are omitted at
 * their defaults. {@code inspect} gives the detail behind each ref.
 */
public final class Snapshot {
    /** Nearest entities listed. The rest are counted in {@code entitiesOmitted}. */
    private static final int MAX_ENTITIES = 64;

    private static final int MAX_CHAT = 20;
    private static final int MAX_TEXT = 256;

    /** Screen text, disconnect reasons, book pages and TAB header/footer. */
    private static final int MAX_LONG_TEXT = 4096;

    private Snapshot() {}

    public static JsonObject capture(Minecraft mc) {
        JsonObject out = new JsonObject();
        ClientLevel level = mc.level;
        LocalPlayer player = mc.player;
        Screen screen = mc.gui == null ? null : mc.gui.screen();
        List<AbstractWidget> shown = Refs.visibleWidgets(screen);

        string(
                out,
                "overlay",
                mc.gui == null || mc.gui.overlay() == null ? null : className(mc.gui.overlay()));
        out.add("screen", ScreenView.screen(mc, screen, shown));
        out.add("world", world(level, player));
        out.add("player", player(mc, player));
        out.add("inventory", ScreenView.inventory(player, ScreenView.playerSlots(mc, shown)));
        WorldView.View view = level == null ? null : WorldView.View.of(mc);
        addEntities(out, mc, level, player, view);
        out.add("target", WorldView.target(mc));
        out.add("camera", WorldView.camera(mc, view));
        out.add("hud", HudView.capture(mc));
        out.add("packs", WorldView.packs(mc));
        return out;
    }

    /** One block as the client knows it. See {@link WorldView#block}. */
    public static JsonObject block(Minecraft mc, int x, int y, int z) {
        return WorldView.block(mc, x, y, z);
    }

    /**
     * Turn the local player toward a point or tracked entity. Accepts {@code look-at X Y Z} with
     * world coordinates, or {@code look-at entity ID} with a network entity id or UUID, aiming at
     * its bounding-box centre from the eyes. The crosshair target updates on the next rendered
     * frame; read it from a later snapshot.
     *
     * @throws IllegalArgumentException for malformed arguments or an unknown entity
     * @throws IllegalStateException without a player in a world
     */
    public static void lookAt(Minecraft mc, Vec3 point, String entity) {
        WorldView.lookAt(mc, point, entity);
    }

    private static JsonElement world(ClientLevel level, LocalPlayer player) {
        if (level == null) return JsonNull.INSTANCE;
        JsonObject out = new JsonObject();
        out.addProperty("dimension", level.dimension().identifier().toString());
        if (player != null)
            level.getBiome(player.blockPosition())
                    .unwrapKey()
                    .ifPresent(key -> out.addProperty("biome", key.identifier().toString()));
        out.addProperty(
                "weather", level.isThundering() ? "thunder" : level.isRaining() ? "rain" : "clear");
        if (level.dimensionType().defaultClock().isPresent())
            out.addProperty("time", Math.floorMod(level.getDefaultClockTime(), 24000L));
        return out;
    }

    private static JsonElement player(Minecraft mc, LocalPlayer player) {
        if (player == null) return JsonNull.INSTANCE;
        JsonObject out = new JsonObject();
        out.addProperty("name", player.getGameProfile().name());
        if (mc.gameMode != null) out.addProperty("mode", mc.gameMode.getPlayerMode().getName());
        out.add("position", position(player.position()));
        out.add("yaw", number(Mth.wrapDegrees(player.getYRot())));
        out.add("pitch", number(player.getXRot()));
        out.addProperty("grounded", player.onGround());
        out.addProperty("selected", player.getInventory().getSelectedSlot() + 1);
        out.add("health", number(player.getHealth(), 1));
        out.add("maxHealth", number(player.getMaxHealth(), 1));
        if (player.getAbsorptionAmount() > 0)
            out.add("absorption", number(player.getAbsorptionAmount(), 1));
        out.addProperty("food", player.getFoodData().getFoodLevel());
        out.add("saturation", number(player.getFoodData().getSaturationLevel(), 1));
        if (player.getAirSupply() < player.getMaxAirSupply())
            out.addProperty("air", player.getAirSupply());
        out.addProperty("armor", player.getArmorValue());
        JsonObject xp = new JsonObject();
        xp.addProperty("level", player.experienceLevel);
        xp.add("progress", number(player.experienceProgress));
        out.add("xp", xp);
        JsonArray effects = new JsonArray();
        for (MobEffectInstance effect : player.getActiveEffects()) {
            JsonObject row = new JsonObject();
            effect.getEffect()
                    .unwrapKey()
                    .ifPresent(key -> row.addProperty("id", key.identifier().toString()));
            row.addProperty("level", effect.getAmplifier() + 1);
            if (!effect.isInfiniteDuration()) row.addProperty("ticks", effect.getDuration());
            effects.add(row);
        }
        if (!effects.isEmpty()) out.add("effects", effects);
        JsonArray cooldowns = new JsonArray();
        for (Map.Entry<Identifier, Integer> e : Items.cooldowns(mc).entrySet()) {
            JsonObject row = new JsonObject();
            row.addProperty("group", e.getKey().toString());
            row.addProperty("ticks", e.getValue());
            cooldowns.add(row);
        }
        if (!cooldowns.isEmpty()) out.add("cooldowns", cooldowns);
        return out;
    }

    /** Nearest tracked entities first, excluding the player. */
    @SuppressWarnings("ReferenceEquality") // Entity.equals only compares network IDs.
    private static void addEntities(
            JsonObject out,
            Minecraft mc,
            ClientLevel level,
            LocalPlayer player,
            WorldView.View view) {
        JsonArray entities = new JsonArray();
        out.add("entities", entities);
        if (level == null || player == null) return;

        List<Entity> nearby = new ArrayList<>();
        for (Entity entity : level.entitiesForRendering()) {
            if (entity != null && entity != player && !entity.isRemoved()) nearby.add(entity);
        }
        nearby.sort(
                Comparator.<Entity>comparingDouble(entity -> entity.distanceToSqr(player))
                        .thenComparingInt(Entity::getId));
        int shown = Math.min(nearby.size(), MAX_ENTITIES);
        for (Entity entity : nearby.subList(0, shown))
            entities.add(entity(mc, entity, player, view));
        if (nearby.size() > shown) out.addProperty("entitiesOmitted", nearby.size() - shown);
    }

    /** One entity at a glance. {@code inspect} adds identity, equipment and view detail. */
    private static JsonObject entity(
            Minecraft mc, Entity entity, LocalPlayer player, WorldView.View view) {
        JsonObject out = new JsonObject();
        out.addProperty("ref", Refs.entity(mc, entity));
        out.addProperty("type", type(entity));
        if (entity instanceof Player || entity.getCustomName() != null)
            out.addProperty("name", text(entity.getName()));
        out.add("distance", number(Math.sqrt(entity.distanceToSqr(player))));
        out.addProperty("visible", WorldView.visible(entity, player));
        JsonObject screen = WorldView.onScreen(mc, entity, view);
        if (screen != null) out.add("screen", screen);
        ItemStack item = carriedItem(entity);
        if (item != null && !item.isEmpty()) Items.compact(out, item);
        if (entity instanceof Display.TextDisplay display && display.textRenderState() != null)
            string(out, "text", text(display.textRenderState().text()));
        return out;
    }

    /** The item a dropped item or item display shows, or null. */
    private static ItemStack carriedItem(Entity entity) {
        if (entity instanceof ItemEntity dropped) return dropped.getItem();
        if (entity instanceof Display.ItemDisplay display && display.itemRenderState() != null)
            return display.itemRenderState().itemStack();
        return null;
    }

    /** Everything {@code inspect} reports about an entity. */
    static JsonObject inspectEntity(Minecraft mc, Entity entity) {
        JsonObject out = identity(entity);
        out.addProperty("ref", Refs.entity(mc, entity));
        out.add("size", size(entity));
        LocalPlayer player = mc.player;
        if (player != null) {
            out.add("distance", number(Math.sqrt(entity.distanceToSqr(player))));
            WorldView.entityDetail(out, mc, entity, player, WorldView.View.of(mc));
        }
        if (entity.getVehicle() != null)
            out.addProperty("vehicle", Refs.entity(mc, entity.getVehicle()));
        if (entity instanceof LivingEntity living) {
            out.add("health", number(living.getHealth(), 1));
            out.add("maxHealth", number(living.getMaxHealth(), 1));
            JsonObject equipment = new JsonObject();
            for (EquipmentSlot slot : EquipmentSlot.VALUES) {
                ItemStack stack = living.getItemBySlot(slot);
                if (!stack.isEmpty()) {
                    JsonObject item = new JsonObject();
                    Items.detail(item, mc, stack);
                    equipment.add(slot.getName(), item);
                }
            }
            out.add("equipment", equipment);
        }
        ItemStack item = carriedItem(entity);
        if (item != null && !item.isEmpty()) {
            JsonObject value = new JsonObject();
            Items.detail(value, mc, item);
            out.add("item", value);
        }
        if (entity instanceof Display.TextDisplay display && display.textRenderState() != null)
            string(out, "text", longText(display.textRenderState().text()));
        return out;
    }

    private static JsonObject size(Entity entity) {
        JsonObject out = new JsonObject();
        out.add("width", number(entity.getBbWidth()));
        out.add("height", number(entity.getBbHeight()));
        return out;
    }

    /** Stable identity for events and inspection. */
    static JsonObject identity(Entity entity) {
        JsonObject out = new JsonObject();
        out.addProperty("id", entity.getId());
        out.addProperty("uuid", entity.getStringUUID());
        out.addProperty("type", type(entity));
        if (entity instanceof Player || entity.getCustomName() != null) {
            out.addProperty("name", text(entity.getName()));
        }
        out.add("position", position(entity.position()));
        if (entity instanceof Player other) {
            Items.addProfile(out, other.getGameProfile());
        } else if (entity instanceof Mannequin mannequin) {
            Items.addProfile(out, mannequin.getProfile());
        }
        return out;
    }

    private static String type(Entity entity) {
        return BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
    }

    /** Hotbar items for {@code wait item}, with one-based slots. */
    static JsonArray hotbar(Inventory inventory) {
        JsonArray out = new JsonArray();
        for (int i = 0; i < Inventory.getSelectionSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) continue;
            JsonObject item = new JsonObject();
            item.addProperty("slot", i + 1);
            Items.compact(item, stack);
            out.add(item);
        }
        return out;
    }

    /** Applied post-processing effects. */
    static JsonArray postEffects(Minecraft mc) {
        JsonArray out = new JsonArray();
        if (mc.gameRenderer == null) return out;
        for (Identifier id : mc.gameRenderer.getAppliedPostEffects()) out.add(id.toString());
        return out;
    }

    /** The newest visible chat lines, oldest first, for {@code wait chat}. */
    static JsonArray chat(ChatComponent chat) {
        JsonArray out = new JsonArray();
        // Vanilla keeps the newest message first.
        if (chat == null || !(Access.CHAT_MESSAGES.get(chat) instanceof List<?> messages))
            return out;
        for (int i = Math.min(messages.size(), MAX_CHAT) - 1; i >= 0; i--) {
            if (messages.get(i) instanceof GuiMessage message) out.add(text(message.content()));
        }
        return out;
    }

    static JsonObject position(Vec3 position) {
        JsonObject out = new JsonObject();
        out.add("x", number(position.x));
        out.add("y", number(position.y));
        out.add("z", number(position.z));
        return out;
    }

    /** Two decimals. JSON has no NaN or infinity. */
    static JsonElement number(double value) {
        return number(value, 2);
    }

    static JsonElement number(double value, int decimals) {
        double scale = Math.pow(10, decimals);
        return Double.isFinite(value)
                ? new JsonPrimitive(Math.round(value * scale) / scale)
                : JsonNull.INSTANCE;
    }

    static String text(Component component) {
        return text(component, MAX_TEXT);
    }

    /**
     * Longer limit for screen text, book pages and TAB header/footer. Accepts any object for
     * reflected fields.
     */
    static String longText(Object component) {
        return component instanceof Component value ? text(value, MAX_LONG_TEXT) : null;
    }

    private static String text(Component component, int limit) {
        if (component == null) return null;
        String value = component.getString();
        if (value.length() <= limit) return value;
        int end = Character.isHighSurrogate(value.charAt(limit - 1)) ? limit - 1 : limit;
        return value.substring(0, end) + "…";
    }

    static void string(JsonObject out, String key, String value) {
        out.add(key, value == null ? JsonNull.INSTANCE : new JsonPrimitive(value));
    }

    /** Anonymous screens have no simple name, so use the nearest named superclass. */
    static String className(Object value) {
        Class<?> type = value.getClass();
        while (type.isAnonymousClass()) type = type.getSuperclass();
        return type.getSimpleName();
    }
}
