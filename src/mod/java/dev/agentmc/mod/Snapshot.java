package dev.agentmc.mod;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.mojang.authlib.GameProfile;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.chat.GuiMessage;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * A JSON view of what the client currently knows. Call only on the game thread.
 *
 * <p>A full capture walks every tracked entity with a block raycast each, so call it on request
 * rather than every tick. {@link #block} and {@link #lookAt} are cheap and independent of a
 * capture.
 */
public final class Snapshot {
    /** Safety cap for pathological worlds. Normal servers track far fewer entities. */
    private static final int MAX_ENTITIES = 1024;

    private static final int MAX_CHAT = 20;
    private static final int MAX_TEXT = 256;

    /** Screen text, disconnect reasons, book pages and TAB header/footer. */
    private static final int MAX_LONG_TEXT = 4096;

    // Vanilla has no getters for these. 26.4 ships unobfuscated, so the names hold at runtime.
    // A missing field degrades that one value instead of breaking the snapshot.
    private static final Field CHAT_MESSAGES = field(ChatComponent.class, "allMessages");
    private static final Field TITLE = field(Hud.class, "title");
    private static final Field SUBTITLE = field(Hud.class, "subtitle");
    private static final Field TITLE_TIME = field(Hud.class, "titleTime");
    private static final Field ACTION_BAR = field(Hud.class, "overlayMessageString");
    private static final Field ACTION_BAR_TIME = field(Hud.class, "overlayMessageTime");

    private Snapshot() {}

    public static JsonObject capture(Minecraft mc) {
        JsonObject out = new JsonObject();
        ClientLevel level = mc.level;
        LocalPlayer player = mc.player;
        Screen screen = mc.gui == null ? null : mc.gui.screen();
        Hud hud = mc.gui == null ? null : mc.gui.hud;

        string(out, "screen", screen == null ? null : className(screen));
        string(out, "world", level == null ? null : level.dimension().identifier().toString());
        string(out, "player", player == null ? null : player.getGameProfile().name());
        out.add("position", player == null ? JsonNull.INSTANCE : position(player.position()));
        out.add(
                "yaw",
                player == null ? JsonNull.INSTANCE : number(Mth.wrapDegrees(player.getYRot())));
        out.add("pitch", player == null ? JsonNull.INSTANCE : number(player.getXRot()));
        if (player == null) {
            out.add("selectedSlot", JsonNull.INSTANCE);
        } else {
            out.addProperty("selectedSlot", player.getInventory().getSelectedSlot() + 1);
        }
        out.add("hotbar", player == null ? new JsonArray() : hotbar(player.getInventory()));
        out.add("equipment", player == null ? new JsonObject() : equipment(player));
        WorldView.View view = level == null ? null : WorldView.View.of(mc);
        addEntities(out, mc, level, player, view);
        out.add("effects", level == null ? new JsonArray() : effects(mc));
        out.add("title", level == null || hud == null ? JsonNull.INSTANCE : title(hud));
        out.add("chat", hud == null ? new JsonArray() : chat(hud.getChat()));

        string(
                out,
                "overlay",
                mc.gui == null || mc.gui.overlay() == null ? null : className(mc.gui.overlay()));
        out.add("camera", WorldView.camera(mc, view));
        out.add("crosshair", WorldView.crosshair(mc));
        out.add("inventory", ScreenView.inventory(player));
        out.add("screenText", ScreenView.screenText(screen));
        out.add("container", ScreenView.container(screen, player));
        out.add("book", ScreenView.book(screen));
        out.add("tabList", WorldView.tabList(mc, hud));
        out.add("packs", WorldView.packs(mc));
        return out;
    }

    /**
     * One block as the client knows it. {@code loaded} is false and {@code status} explains why for
     * a missing world, an unloaded chunk or a position outside the build height, so air is never
     * confused with unknown.
     */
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
    public static void lookAt(Minecraft mc, String[] args) {
        WorldView.lookAt(mc, args);
    }

    static JsonArray hotbar(Inventory inventory) {
        JsonArray out = new JsonArray();
        for (int i = 0; i < Inventory.getSelectionSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) continue;
            JsonObject item = new JsonObject();
            item.addProperty("slot", i + 1);
            describeItem(item, stack);
            out.add(item);
        }
        return out;
    }

    /** Every tracked entity, nearest first. The cap only applies to pathological entity counts. */
    private static void addEntities(
            JsonObject out,
            Minecraft mc,
            ClientLevel level,
            LocalPlayer player,
            WorldView.View view) {
        JsonArray entities = new JsonArray();
        out.add("nearbyEntities", entities);
        out.addProperty("entitiesOmitted", 0);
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
        out.addProperty("entitiesOmitted", nearby.size() - shown);
    }

    static JsonObject identity(Entity entity) {
        JsonObject out = new JsonObject();
        out.addProperty("id", entity.getId());
        out.addProperty("uuid", entity.getStringUUID());
        out.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
        if (entity instanceof Player || entity.getCustomName() != null) {
            out.addProperty("name", text(entity.getName()));
        }
        out.add("position", position(entity.position()));
        if (entity instanceof Player other) {
            addProfile(out, other.getGameProfile());
        } else if (entity instanceof Mannequin mannequin) {
            addProfile(out, mannequin.getProfile());
        }
        return out;
    }

    private static JsonObject entity(
            Minecraft mc, Entity entity, LocalPlayer player, WorldView.View view) {
        JsonObject out = identity(entity);
        out.add("distance", number(Math.sqrt(entity.distanceToSqr(player))));
        if (entity.isInvisible()) out.addProperty("invisible", true);
        WorldView.entityView(out, mc, entity, player, view);

        if (entity instanceof LivingEntity living) {
            JsonObject equipment = equipment(living);
            if (!equipment.isEmpty()) out.add("equipment", equipment);
        } else if (entity instanceof ItemEntity dropped) {
            addItem(out, dropped.getItem());
        } else if (entity instanceof Display.ItemDisplay display
                && display.itemRenderState() != null) {
            addItem(out, display.itemRenderState().itemStack());
        } else if (entity instanceof Display.TextDisplay display
                && display.textRenderState() != null) {
            string(out, "text", text(display.textRenderState().text()));
        }
        return out;
    }

    private static JsonObject equipment(LivingEntity entity) {
        JsonObject out = new JsonObject();
        for (EquipmentSlot slot : EquipmentSlot.VALUES) {
            addItem(out, slot.getName(), entity.getItemBySlot(slot));
        }
        return out;
    }

    private static void addItem(JsonObject out, ItemStack stack) {
        addItem(out, "item", stack);
    }

    private static void addItem(JsonObject out, String key, ItemStack stack) {
        if (stack == null || stack.isEmpty()) return;
        JsonObject item = new JsonObject();
        describeItem(item, stack);
        out.add(key, item);
    }

    static void describeItem(JsonObject out, ItemStack stack) {
        out.addProperty("item", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
        Identifier model = stack.get(DataComponents.ITEM_MODEL);
        string(out, "model", model == null ? null : model.toString());
        out.addProperty("name", text(stack.getHoverName()));
        out.addProperty("count", stack.getCount());
        ResolvableProfile profile = stack.get(DataComponents.PROFILE);
        if (profile != null) addProfile(out, profile);
    }

    private static void addProfile(JsonObject out, ResolvableProfile profile) {
        if (profile == null) return;
        addProfile(out, profile.partialProfile());
        profile.skinPatch()
                .body()
                .ifPresent(
                        skin -> {
                            if (!out.has("profile")) out.add("profile", new JsonObject());
                            out.getAsJsonObject("profile")
                                    .addProperty("skin", skin.id().toString());
                        });
    }

    private static void addProfile(JsonObject out, GameProfile profile) {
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

    static JsonArray effects(Minecraft mc) {
        JsonArray out = new JsonArray();
        if (mc.gameRenderer == null) return out;
        for (Identifier id : mc.gameRenderer.getAppliedPostEffects()) out.add(id.toString());
        return out;
    }

    /** Title, subtitle and action bar while on screen, or null when none are. */
    private static JsonElement title(Hud hud) {
        JsonObject out = new JsonObject();
        if (read(TITLE_TIME, hud) instanceof Integer time && time > 0) {
            if (read(TITLE, hud) instanceof Component title) {
                out.addProperty("title", text(title));
                if (read(SUBTITLE, hud) instanceof Component subtitle)
                    out.addProperty("subtitle", text(subtitle));
            }
        }
        if (read(ACTION_BAR_TIME, hud) instanceof Integer time
                && time > 0
                && read(ACTION_BAR, hud) instanceof Component message) {
            out.addProperty("actionBar", text(message));
        }
        return out.isEmpty() ? JsonNull.INSTANCE : out;
    }

    static JsonArray chat(ChatComponent chat) {
        JsonArray out = new JsonArray();
        // Vanilla keeps the newest message first.
        if (chat == null || !(read(CHAT_MESSAGES, chat) instanceof List<?> messages)) return out;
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

    static Field field(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException missing) {
            return null;
        }
    }

    static Method method(Class<?> owner, String name, Class<?>... parameters) {
        try {
            Method method = owner.getDeclaredMethod(name, parameters);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException | RuntimeException missing) {
            return null;
        }
    }

    static Object read(Field field, Object owner) {
        try {
            return field == null || owner == null ? null : field.get(owner);
        } catch (IllegalAccessException | IllegalArgumentException denied) {
            return null;
        }
    }
}
