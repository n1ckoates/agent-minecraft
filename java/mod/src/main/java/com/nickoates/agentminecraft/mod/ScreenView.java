package com.nickoates.agentminecraft.mod;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.ProgressScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.gui.screens.inventory.BookEditScreen;
import net.minecraft.client.gui.screens.inventory.BookViewScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/** The open screen, its widgets and slots, and the player's inventory. Game thread only. */
final class ScreenView {
    private static final int MAX_WIDGETS = 128;

    private ScreenView() {}

    /** The open screen, or null. {@code shown} holds its visible widgets. */
    static JsonElement screen(Minecraft mc, Screen screen, List<AbstractWidget> shown) {
        if (screen == null) return JsonNull.INSTANCE;
        JsonObject out = new JsonObject();
        out.addProperty("class", Snapshot.className(screen));
        optional(out, "title", Snapshot.longText(screen.getTitle()));

        if (screen instanceof DisconnectedScreen
                && Access.DISCONNECT_DETAILS.get(screen) instanceof DisconnectionDetails details) {
            optional(out, "disconnectReason", Snapshot.longText(details.reason()));
        }
        if (screen instanceof ConfirmScreen)
            optional(out, "message", Snapshot.longText(Access.CONFIRM_MESSAGE.get(screen)));
        if (screen instanceof ProgressScreen) {
            optional(out, "header", Snapshot.longText(Access.PROGRESS_HEADER.get(screen)));
            optional(out, "stage", Snapshot.longText(Access.PROGRESS_STAGE.get(screen)));
            if (Access.PROGRESS.get(screen) instanceof Integer progress)
                out.addProperty("progress", progress);
        }
        if (screen instanceof AbstractSignEditScreen
                && Access.SIGN_MESSAGES.get(screen) instanceof String[] lines) {
            JsonArray sign = new JsonArray();
            for (String line : lines) sign.add(line);
            out.add("sign", sign);
        }
        JsonElement book = book(screen);
        if (!book.isJsonNull()) out.add("book", book);

        JsonArray widgets = new JsonArray();
        JsonArray slots = new JsonArray();
        for (AbstractWidget widget : shown) {
            if (widget instanceof SlotWidget sw) {
                Slot slot = sw.slot();
                if (!slot.isActive() || Refs.playerSlot(mc.player, slot) > 0) continue;
                JsonObject value = new JsonObject();
                value.addProperty("ref", Refs.slot(mc, slot));
                if (!slot.getItem().isEmpty()) Items.compact(value, slot.getItem());
                bounds(value, widget);
                slots.add(value);
            } else if (widgets.size() < MAX_WIDGETS) {
                widgets.add(widget(mc, widget));
            }
        }
        if (!widgets.isEmpty()) out.add("widgets", widgets);
        if (screen instanceof AbstractContainerScreen<?> container) {
            AbstractContainerMenu menu = container.getMenu();
            try {
                out.addProperty(
                        "menu", String.valueOf(BuiltInRegistries.MENU.getKey(menu.getType())));
            } catch (UnsupportedOperationException playerInventory) {
                // The player's own inventory menu has no registered type.
            }
            if (!slots.isEmpty()) out.add("slots", slots);
            if (!menu.getCarried().isEmpty()) out.add("carried", Items.compact(menu.getCarried()));
        }
        return out;
    }

    /** One widget at a glance: ref, type, label, bounds and any non-default state. */
    private static JsonObject widget(Minecraft mc, AbstractWidget widget) {
        JsonObject value = new JsonObject();
        value.addProperty("ref", Refs.widget(mc, widget));
        value.addProperty("type", type(widget));
        optional(value, "text", Snapshot.longText(widget.getMessage()));
        bounds(value, widget);
        state(value, widget);
        if (!widget.active) value.addProperty("active", false);
        if (widget.isFocused()) value.addProperty("focused", true);
        return value;
    }

    private static void state(JsonObject value, AbstractWidget widget) {
        if (widget instanceof EditBox box) value.addProperty("value", box.getValue());
        if (widget instanceof MultiLineEditBox box) value.addProperty("value", box.getValue());
        if (widget instanceof Checkbox box) value.addProperty("checked", box.selected());
    }

    /** Every field {@code inspect} reports about a widget or slot widget. */
    static JsonObject inspectWidget(Minecraft mc, AbstractWidget widget) {
        JsonObject out = new JsonObject();
        out.addProperty("ref", Refs.widget(mc, widget));
        out.addProperty("type", type(widget));
        if (widget instanceof SlotWidget sw) {
            slot(out, mc, sw.slot());
        } else {
            Snapshot.string(out, "text", Snapshot.longText(widget.getMessage()));
            state(out, widget);
        }
        bounds(out, widget);
        out.addProperty("active", widget.active);
        out.addProperty("visible", widget.isVisible());
        out.addProperty("focused", widget.isFocused());
        out.addProperty("hovered", widget.isHovered());
        return out;
    }

    private static void slot(JsonObject out, Minecraft mc, Slot slot) {
        int own = Refs.playerSlot(mc.player, slot);
        out.addProperty("owner", own > 0 ? "player" : "container");
        if (own > 0) out.addProperty("slot", own);
        out.addProperty("menuIndex", slot.index);
        if (slot.getSection() != null)
            out.addProperty("section", slot.getSection().name().toLowerCase(Locale.ROOT));
        out.addProperty("slotActive", slot.isActive());
        if (!slot.getItem().isEmpty()) Items.detail(out, mc, slot.getItem());
    }

    /** A player slot the open screen does not show: its item without bounds. */
    static JsonObject inspectPlayerSlot(Minecraft mc, int number) {
        LocalPlayer player = mc.player;
        if (player == null) throw new IllegalStateException("No player");
        JsonObject out = new JsonObject();
        out.addProperty("ref", "@s" + number);
        out.addProperty("owner", "player");
        out.addProperty("slot", number);
        ItemStack stack = player.getInventory().getItem(number - 1);
        if (!stack.isEmpty()) Items.detail(out, mc, stack);
        return out;
    }

    /** The visible slot widgets of the player's own slots, by one-based slot number. */
    static Map<Integer, AbstractWidget> playerSlots(Minecraft mc, List<AbstractWidget> shown) {
        Map<Integer, AbstractWidget> out = new HashMap<>();
        for (AbstractWidget widget : shown) {
            if (widget instanceof SlotWidget sw && sw.slot().isActive()) {
                int own = Refs.playerSlot(mc.player, sw.slot());
                if (own > 0) out.putIfAbsent(own, widget);
            }
        }
        return out;
    }

    /**
     * Occupied player slots, plus empty ones the open screen shows. Refs @s1 to @s41 number the
     * slots: 1–9 hotbar, 10–36 backpack, 37–40 armor from feet to head, 41 offhand.
     */
    static JsonArray inventory(LocalPlayer player, Map<Integer, AbstractWidget> shown) {
        JsonArray out = new JsonArray();
        if (player == null) return out;
        Inventory inventory = player.getInventory();
        for (int n = 1; n <= Refs.PLAYER_SLOTS; n++) {
            ItemStack stack = inventory.getItem(n - 1);
            AbstractWidget widget = shown.get(n);
            if (stack.isEmpty() && widget == null) continue;
            JsonObject item = new JsonObject();
            item.addProperty("ref", "@s" + n);
            if (!stack.isEmpty()) Items.compact(item, stack);
            if (widget != null) bounds(item, widget);
            out.add(item);
        }
        return out;
    }

    static void bounds(JsonObject out, AbstractWidget widget) {
        out.addProperty("x", widget.getX());
        out.addProperty("y", widget.getY());
        out.addProperty("w", widget.getWidth());
        out.addProperty("h", widget.getHeight());
    }

    /** The current page of an open written or writable book, or null. */
    private static JsonElement book(Screen screen) {
        List<String> pages = new ArrayList<>();
        int page;
        if (screen instanceof BookViewScreen) {
            if (Access.BOOK_ACCESS.get(screen) instanceof BookViewScreen.BookAccess access) {
                for (Component text : access.pages()) pages.add(Snapshot.longText(text));
            }
            page = Access.BOOK_PAGE.get(screen) instanceof Integer p ? p : 0;
        } else if (screen instanceof BookEditScreen) {
            if (Access.EDIT_PAGES.get(screen) instanceof List<?> raw) {
                for (Object text : raw) pages.add(String.valueOf(text));
            }
            page = Access.EDIT_PAGE.get(screen) instanceof Integer p ? p : 0;
        } else {
            return JsonNull.INSTANCE;
        }
        JsonObject out = new JsonObject();
        out.addProperty("page", page + 1);
        out.addProperty("pages", pages.size());
        if (page >= 0 && page < pages.size()) out.addProperty("text", pages.get(page));
        return out;
    }

    /** A widget's simple class name, qualified by its outer class, such as Button.Plain. */
    private static String type(AbstractWidget widget) {
        Class<?> type = widget.getClass();
        while (type.isAnonymousClass()) type = type.getSuperclass();
        Class<?> outer = type.getEnclosingClass();
        return outer == null
                ? type.getSimpleName()
                : outer.getSimpleName() + "." + type.getSimpleName();
    }

    private static void optional(JsonObject out, String key, String value) {
        if (value != null && !value.isEmpty()) out.addProperty(key, value);
    }
}
