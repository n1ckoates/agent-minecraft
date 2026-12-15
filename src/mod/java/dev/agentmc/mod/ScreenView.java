package dev.agentmc.mod;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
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

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Text and contents of the open screen, the player's inventory and books. Call only on the game
 * thread.
 */
final class ScreenView {
    private static final int MAX_WIDGETS = 128;

    private static final Field RENDERABLES = Snapshot.field(Screen.class, "renderables");
    private static final Field DISCONNECT_DETAILS =
            Snapshot.field(DisconnectedScreen.class, "details");
    private static final Field CONFIRM_MESSAGE = Snapshot.field(ConfirmScreen.class, "message");
    private static final Field PROGRESS_HEADER = Snapshot.field(ProgressScreen.class, "header");
    private static final Field PROGRESS_STAGE = Snapshot.field(ProgressScreen.class, "stage");
    private static final Field PROGRESS = Snapshot.field(ProgressScreen.class, "progress");
    private static final Field SIGN_MESSAGES =
            Snapshot.field(AbstractSignEditScreen.class, "messages");
    private static final Field BOOK_ACCESS = Snapshot.field(BookViewScreen.class, "bookAccess");
    private static final Field BOOK_PAGE = Snapshot.field(BookViewScreen.class, "currentPage");
    private static final Field EDIT_PAGES = Snapshot.field(BookEditScreen.class, "pages");
    private static final Field EDIT_PAGE = Snapshot.field(BookEditScreen.class, "currentPage");

    private ScreenView() {}

    /** Accessible text of the open screen, or null without one. */
    static JsonElement screenText(Screen screen) {
        if (screen == null) return JsonNull.INSTANCE;
        JsonObject out = new JsonObject();
        out.addProperty("class", Snapshot.className(screen));
        Snapshot.string(out, "title", Snapshot.longText(screen.getTitle()));

        if (screen instanceof DisconnectedScreen
                && Snapshot.read(DISCONNECT_DETAILS, screen)
                        instanceof DisconnectionDetails details) {
            Snapshot.string(out, "disconnectReason", Snapshot.longText(details.reason()));
        }
        if (screen instanceof ConfirmScreen) {
            Snapshot.string(
                    out, "message", Snapshot.longText(Snapshot.read(CONFIRM_MESSAGE, screen)));
        }
        if (screen instanceof ProgressScreen) {
            Snapshot.string(
                    out, "header", Snapshot.longText(Snapshot.read(PROGRESS_HEADER, screen)));
            Snapshot.string(out, "stage", Snapshot.longText(Snapshot.read(PROGRESS_STAGE, screen)));
            if (Snapshot.read(PROGRESS, screen) instanceof Integer progress)
                out.addProperty("progress", progress);
        }
        if (screen instanceof AbstractSignEditScreen
                && Snapshot.read(SIGN_MESSAGES, screen) instanceof String[] lines) {
            JsonArray sign = new JsonArray();
            for (String line : lines) sign.add(line);
            out.add("signLines", sign);
        }

        String narration = Snapshot.longText(safeNarration(screen));
        if (narration != null && !narration.isBlank()) out.addProperty("narration", narration);
        out.add("widgets", widgets(screen));
        return out;
    }

    private static Component safeNarration(Screen screen) {
        try {
            return screen.getNarrationMessage();
        } catch (RuntimeException failed) {
            return null;
        }
    }

    /** Widgets in insertion order: interactive children, then render-only labels. */
    private static JsonArray widgets(Screen screen) {
        JsonArray out = new JsonArray();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        addWidgets(out, seen, screen.children());
        if (Snapshot.read(RENDERABLES, screen) instanceof List<?> renderables)
            addWidgets(out, seen, renderables);
        return out;
    }

    private static void addWidgets(JsonArray out, Set<Object> seen, List<?> candidates) {
        for (Object candidate : candidates) {
            if (out.size() >= MAX_WIDGETS) return;
            if (!(candidate instanceof AbstractWidget widget) || !seen.add(widget)) continue;
            JsonObject value = new JsonObject();
            value.addProperty("type", Snapshot.className(widget));
            value.addProperty("x", widget.getX());
            value.addProperty("y", widget.getY());
            value.addProperty("w", widget.getWidth());
            value.addProperty("h", widget.getHeight());
            Snapshot.string(value, "text", Snapshot.longText(widget.getMessage()));
            if (widget instanceof EditBox box) value.addProperty("value", box.getValue());
            if (widget instanceof MultiLineEditBox box) value.addProperty("value", box.getValue());
            if (!widget.active) value.addProperty("active", false);
            if (!widget.isVisible()) value.addProperty("visible", false);
            if (widget.isFocused()) value.addProperty("focused", true);
            if (widget instanceof SlotWidget sw) value.addProperty("slot", sw.slot().index);
            out.add(value);
            if (widget instanceof ContainerEventHandler group)
                addWidgets(out, seen, group.children());
        }
    }

    /** Every non-empty main inventory slot. Index 0-8 is the hotbar, 9-35 the backpack. */
    static JsonArray inventory(LocalPlayer player) {
        JsonArray out = new JsonArray();
        if (player == null) return out;
        Inventory inventory = player.getInventory();
        List<ItemStack> items = inventory.getNonEquipmentItems();
        for (int i = 0; i < items.size(); i++) {
            ItemStack stack = items.get(i);
            if (stack.isEmpty()) continue;
            JsonObject item = new JsonObject();
            item.addProperty("index", i);
            Snapshot.describeItem(item, stack);
            out.add(item);
        }
        return out;
    }

    /** Slots of the open container screen, including the player inventory screen, or null. */
    static JsonElement container(Screen screen, LocalPlayer player) {
        if (!(screen instanceof AbstractContainerScreen<?> containerScreen) || player == null)
            return JsonNull.INSTANCE;
        AbstractContainerMenu menu = containerScreen.getMenu();
        JsonObject out = new JsonObject();
        Snapshot.string(out, "title", Snapshot.longText(screen.getTitle()));
        out.addProperty("containerId", menu.containerId);
        out.addProperty("stateId", menu.getStateId());
        try {
            out.addProperty("menu", String.valueOf(BuiltInRegistries.MENU.getKey(menu.getType())));
        } catch (UnsupportedOperationException playerInventory) {
            out.addProperty("menu", "player_inventory");
        }
        out.addProperty("size", menu.slots.size());
        JsonArray slots = new JsonArray();
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            ItemStack stack = slot.getItem();
            if (stack.isEmpty()) continue;
            JsonObject value = new JsonObject();
            value.addProperty("index", i);
            value.addProperty(
                    "owner", slot.container == player.getInventory() ? "player" : "container");
            value.addProperty("containerSlot", slot.getContainerSlot());
            if (slot.getSection() != null)
                value.addProperty("section", slot.getSection().name().toLowerCase(Locale.ROOT));
            if (!slot.isActive()) value.addProperty("active", false);
            Snapshot.describeItem(value, stack);
            slots.add(value);
        }
        out.add("slots", slots);
        ItemStack carried = menu.getCarried();
        if (!carried.isEmpty()) {
            JsonObject value = new JsonObject();
            Snapshot.describeItem(value, carried);
            out.add("carried", value);
        }
        return out;
    }

    /** Pages of an open written or writable book, or null. */
    static JsonElement book(Screen screen) {
        JsonObject out = new JsonObject();
        JsonArray pages = new JsonArray();
        if (screen instanceof BookViewScreen) {
            out.addProperty("mode", "view");
            if (Snapshot.read(BOOK_ACCESS, screen) instanceof BookViewScreen.BookAccess access) {
                for (Component page : access.pages()) pages.add(Snapshot.longText(page));
            }
            if (Snapshot.read(BOOK_PAGE, screen) instanceof Integer page)
                out.addProperty("page", page + 1);
        } else if (screen instanceof BookEditScreen) {
            out.addProperty("mode", "edit");
            if (Snapshot.read(EDIT_PAGES, screen) instanceof List<?> raw) {
                for (Object page : raw) pages.add(String.valueOf(page));
            }
            if (Snapshot.read(EDIT_PAGE, screen) instanceof Integer page)
                out.addProperty("page", page + 1);
        } else {
            return JsonNull.INSTANCE;
        }
        out.addProperty("pageCount", pages.size());
        out.add("pages", pages);
        return out;
    }
}
