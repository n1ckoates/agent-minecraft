package com.nickoates.agentminecraft.mod;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.Slot;

/**
 * Session-scoped references to things an agent can act on. Call only on the game thread.
 *
 * <ul>
 *   <li>{@code @eN} names a tracked entity by UUID. It survives re-tracking and fails once the
 *       client no longer tracks the entity.
 *   <li>{@code @bN} names a block position in one dimension. It fails in another dimension.
 *   <li>{@code @wN} names a widget of the open screen. It fails once the widget leaves the screen.
 *   <li>{@code @sN} names an inventory slot. {@code @s1} to {@code @s41} are the player's own slots
 *       by one-based number: 1–9 hotbar, 10–36 backpack, 37–40 feet, legs, chest and head, 41
 *       offhand. Other slots of an open container receive higher numbers that fail once its screen
 *       closes.
 * </ul>
 *
 * Numbers are never reused within a session, so a stale ref fails rather than hitting a new target.
 */
public final class Refs {
    /** The player's own slots, by zero-based inventory index 0–40. */
    static final int PLAYER_SLOTS = 41;

    private static final Pattern REF = Pattern.compile("@([ebws])([1-9][0-9]{0,8})");

    private static final Map<UUID, Integer> entityRefs = new HashMap<>();
    private static final Map<Integer, UUID> entities = new HashMap<>();
    private static final Map<Place, Integer> blockRefs = new HashMap<>();
    private static final Map<Integer, Place> blocks = new HashMap<>();

    // Widget and container slot refs belong to one screen. Numbers keep counting across screens.
    private static Object screen, connection;
    private static final IdentityHashMap<Object, Integer> widgetRefs = new IdentityHashMap<>();
    private static final Map<Integer, AbstractWidget> widgets = new HashMap<>();
    private static final IdentityHashMap<Object, Integer> slotRefs = new IdentityHashMap<>();
    private static final Map<Integer, Slot> slots = new HashMap<>();
    private static int nextEntity = 1, nextBlock = 1, nextWidget = 1, nextSlot = PLAYER_SLOTS + 1;

    private record Place(String dimension, BlockPos pos) {}

    private Refs() {}

    // Blocks

    /** The ref for a block position in the current dimension. */
    public static String block(Minecraft mc, BlockPos pos) {
        String dimension = dimension(mc);
        if (dimension == null) throw new IllegalStateException("No world");
        BlockPos key = pos.immutable();
        Place id = new Place(dimension, key);
        Integer n = blockRefs.get(id);
        if (n == null) {
            n = nextBlock++;
            blockRefs.put(id, n);
            blocks.put(n, id);
        }
        return "@b" + n;
    }

    /**
     * The position a block ref names.
     *
     * @throws IllegalArgumentException for a malformed or unknown ref
     * @throws IllegalStateException in another dimension or without a world
     */
    public static BlockPos block(Minecraft mc, String ref) {
        Place place = blocks.get(number(ref, 'b'));
        if (place == null)
            throw nextBlock > number(ref, 'b') ? stale(ref, "the connection closed") : unknown(ref);
        if (!place.dimension().equals(dimension(mc)))
            throw stale(ref, "it names a block in " + place.dimension());
        return place.pos();
    }

    // Entities

    /** The ref for a tracked entity. */
    public static String entity(Minecraft mc, Entity entity) {
        return "@e" + entityRefs.computeIfAbsent(entity.getUUID(), Refs::newEntity);
    }

    private static int newEntity(UUID uuid) {
        int n = nextEntity++;
        entities.put(n, uuid);
        return n;
    }

    /**
     * The tracked entity an entity ref names.
     *
     * @throws IllegalArgumentException for a malformed or unknown ref
     * @throws IllegalStateException once the client no longer tracks the entity
     */
    public static Entity entity(Minecraft mc, String ref) {
        UUID uuid = entities.get(number(ref, 'e'));
        if (uuid == null)
            throw nextEntity > number(ref, 'e')
                    ? stale(ref, "the connection closed")
                    : unknown(ref);
        Entity entity = mc.level == null ? null : mc.level.getEntity(uuid);
        if (entity == null || entity.isRemoved())
            throw stale(ref, "the client no longer tracks the entity");
        return entity;
    }

    // Widgets and slots

    /** The ref for a widget of the open screen, or for the slot a slot widget shows. */
    public static String widget(Minecraft mc, AbstractWidget widget) {
        if (widget instanceof SlotWidget slot) return slot(mc, slot.slot());
        sync(mc);
        Integer n = widgetRefs.get(widget);
        if (n == null) {
            n = nextWidget++;
            widgetRefs.put(widget, n);
            widgets.put(n, widget);
        }
        return "@w" + n;
    }

    /** The ref for a menu slot of the open screen. */
    static String slot(Minecraft mc, Slot slot) {
        int own = playerSlot(mc.player, slot);
        if (own > 0) return "@s" + own;
        sync(mc);
        Integer n = slotRefs.get(slot);
        if (n == null) {
            n = nextSlot++;
            slotRefs.put(slot, n);
            slots.put(n, slot);
        }
        return "@s" + n;
    }

    /** The one-based player slot a menu slot shows, or 0 for any other slot. */
    @SuppressWarnings("ReferenceEquality") // Only the player's own Inventory object is theirs.
    static int playerSlot(LocalPlayer player, Slot slot) {
        if (player == null || slot.container != player.getInventory()) return 0;
        int index = slot.getContainerSlot();
        return index >= 0 && index < PLAYER_SLOTS ? index + 1 : 0;
    }

    /**
     * The visible widget of the open screen that a widget or slot ref names. A slot ref resolves to
     * the slot widget showing that slot.
     *
     * @throws IllegalArgumentException for a malformed or unknown ref
     * @throws IllegalStateException when the open screen does not show it
     */
    @SuppressWarnings("ReferenceEquality") // Widgets compare by identity.
    public static AbstractWidget widget(Minecraft mc, String ref) {
        Matcher m = parse(ref);
        char kind = m.group(1).charAt(0);
        if (kind != 'w' && kind != 's')
            throw new IllegalArgumentException("Expected a widget or slot ref: " + ref);
        int n = Integer.parseInt(m.group(2));
        sync(mc);
        List<AbstractWidget> shown = visibleWidgets(mc.gui.screen());
        if (kind == 'w') {
            AbstractWidget widget = widgets.get(n);
            if (widget == null) throw nextWidget > n ? stale(ref, CLOSED) : unknown(ref);
            for (AbstractWidget w : shown) if (w == widget) return widget;
            throw stale(ref, "the widget is no longer shown");
        }
        if (n > PLAYER_SLOTS && !slots.containsKey(n))
            throw nextSlot > n ? stale(ref, CLOSED) : unknown(ref);
        for (AbstractWidget w : shown)
            if (w instanceof SlotWidget sw && sw.slot().isActive() && matches(mc, sw.slot(), n))
                return w;
        if (n <= PLAYER_SLOTS)
            throw new IllegalStateException("The open screen does not show " + ref);
        throw stale(ref, "the slot is no longer shown");
    }

    private static final String CLOSED = "its screen closed";

    @SuppressWarnings("ReferenceEquality") // Slots compare by identity.
    private static boolean matches(Minecraft mc, Slot slot, int n) {
        return n <= PLAYER_SLOTS ? playerSlot(mc.player, slot) == n : slots.get(n) == slot;
    }

    /**
     * The hotbar slot 1–9 a slot ref names. Also accepts a plain number 1–9.
     *
     * @throws IllegalArgumentException for anything but a hotbar slot
     */
    public static int hotbar(Minecraft mc, String ref) {
        int n;
        if (ref.matches("[1-9]")) n = Integer.parseInt(ref);
        else n = number(ref, 's');
        if (n > 9) throw new IllegalArgumentException(ref + " is not a hotbar slot @s1–@s9");
        return n;
    }

    /** Every widget of {@code screen} in tree order, interactive children before labels. */
    static List<AbstractWidget> allWidgets(Screen screen) {
        List<AbstractWidget> out = new ArrayList<>();
        if (screen == null) return out;
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        collect(out, seen, screen.children());
        if (Access.RENDERABLES.get(screen) instanceof List<?> renderables)
            collect(out, seen, renderables);
        return out;
    }

    static List<AbstractWidget> visibleWidgets(Screen screen) {
        List<AbstractWidget> out = allWidgets(screen);
        out.removeIf(w -> !w.isVisible());
        return out;
    }

    private static void collect(List<AbstractWidget> out, Set<Object> seen, List<?> candidates) {
        for (Object candidate : candidates) {
            if (!(candidate instanceof AbstractWidget widget) || !seen.add(widget)) continue;
            out.add(widget);
            if (widget instanceof ContainerEventHandler group) collect(out, seen, group.children());
        }
    }

    /** Drops widget and container slot refs when the screen changes. */
    @SuppressWarnings("ReferenceEquality") // Screens compare by identity.
    static void sync(Minecraft mc) {
        if (connection != mc.getConnection()) {
            connection = mc.getConnection();
            entityRefs.clear();
            entities.clear();
            blockRefs.clear();
            blocks.clear();
        }
        Screen current = mc.gui.screen();
        if (current == screen) return;
        screen = current;
        widgetRefs.clear();
        widgets.clear();
        slotRefs.clear();
        slots.clear();
    }

    // Parsing

    /** The kind of a well-formed ref: 'e', 'b', 'w' or 's'. */
    static char kind(String ref) {
        return parse(ref).group(1).charAt(0);
    }

    private static Matcher parse(String ref) {
        Matcher m = REF.matcher(ref);
        if (!m.matches())
            throw new IllegalArgumentException(
                    "Expected a ref such as @e1, @b1, @w1 or @s1: " + ref);
        return m;
    }

    static int number(String ref, char kind) {
        Matcher m = parse(ref);
        if (m.group(1).charAt(0) != kind)
            throw new IllegalArgumentException("Expected an @" + kind + " ref: " + ref);
        return Integer.parseInt(m.group(2));
    }

    private static String dimension(Minecraft mc) {
        return mc.level == null ? null : mc.level.dimension().identifier().toString();
    }

    private static IllegalArgumentException unknown(String ref) {
        return new IllegalArgumentException("Unknown ref " + ref + ". Take a snapshot for refs.");
    }

    private static IllegalStateException stale(String ref, String why) {
        return new IllegalStateException(
                "Stale ref " + ref + ": " + why + ". Take a new snapshot.");
    }
}
