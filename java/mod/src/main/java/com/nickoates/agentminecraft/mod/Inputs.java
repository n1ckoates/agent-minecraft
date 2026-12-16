package com.nickoates.agentminecraft.mod;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import java.util.*;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import org.lwjgl.sdl.SDLKeyboard;

/**
 * Synthetic keyboard and mouse input delivered through the client's own KeyboardHandler and
 * MouseHandler, addressed to the game window's handle. Nothing reaches the operating system. Call
 * only on the game thread.
 *
 * <p>Pointer coordinates are GUI-scaled by default, the same space screens and widgets use. {@code
 * --px} takes framebuffer pixels instead, matching screenshots.
 */
public final class Inputs {
    private Inputs() {}

    /** Keyboard scancodes and mouse buttons currently held down by this class. */
    private static final Map<String, Held> held = new LinkedHashMap<>();

    private record Held(InputConstants.Key key, int modifiers) {}

    // ---------------------------------------------------------------- mappings

    private static final Map<String, String> ALIASES =
            Map.ofEntries(
                    Map.entry("forward", "key.forward"),
                    Map.entry("back", "key.back"),
                    Map.entry("left", "key.left"),
                    Map.entry("right", "key.right"),
                    Map.entry("jump", "key.jump"),
                    Map.entry("sneak", "key.sneak"),
                    Map.entry("sprint", "key.sprint"),
                    Map.entry("attack", "key.attack"),
                    Map.entry("use", "key.use"),
                    Map.entry("tab", "key.playerlist"),
                    Map.entry("playerlist", "key.playerlist"),
                    Map.entry("perspective", "key.togglePerspective"),
                    Map.entry("swap", "key.swapOffhand"),
                    Map.entry("offhand", "key.swapOffhand"),
                    Map.entry("pick", "key.pickItem"));

    /**
     * Resolve a key mapping by alias (forward, back, left, right, jump, sneak, sprint, attack, use,
     * tab, perspective, swap, pick), by mapping id ({@code key.inventory}, {@code key.hotbar.3}) or
     * by an id without its {@code key.} prefix, case-insensitively ({@code inventory}, {@code
     * togglePerspective}, {@code hotbar.3}). Mod mappings resolve the same way.
     */
    public static KeyMapping key(Minecraft mc, String name) {
        KeyMapping k = mapping(mc, name);
        if (k == null) throw new IllegalArgumentException("Unknown key mapping: " + name);
        return k;
    }

    private static KeyMapping mapping(Minecraft mc, String name) {
        String id = ALIASES.getOrDefault(name.toLowerCase(Locale.ROOT), name);
        KeyMapping exact = KeyMapping.get(id);
        if (exact != null) return exact;
        for (KeyMapping k : mc.options.keyMappings) {
            String n = k.getName();
            if (n.equalsIgnoreCase(id) || n.equalsIgnoreCase("key." + id)) return k;
        }
        return null;
    }

    // ---------------------------------------------------------------- raw keys

    private static final Map<String, String> KEY_NAMES =
            Map.ofEntries(
                    Map.entry("esc", "Escape"),
                    Map.entry("enter", "Return"),
                    Map.entry("shift", "Left Shift"),
                    Map.entry("lshift", "Left Shift"),
                    Map.entry("rshift", "Right Shift"),
                    Map.entry("ctrl", "Left Ctrl"),
                    Map.entry("control", "Left Ctrl"),
                    Map.entry("lctrl", "Left Ctrl"),
                    Map.entry("rctrl", "Right Ctrl"),
                    Map.entry("alt", "Left Alt"),
                    Map.entry("lalt", "Left Alt"),
                    Map.entry("ralt", "Right Alt"),
                    Map.entry("cmd", "Left GUI"),
                    Map.entry("super", "Left GUI"),
                    Map.entry("del", "Delete"),
                    Map.entry("pgup", "PageUp"),
                    Map.entry("pgdn", "PageDown"),
                    Map.entry("grave", "`"),
                    Map.entry("tilde", "`"));

    /**
     * Resolve a physical key: an SDL scancode name (Escape, F5, Tab, E, Space, Return, "Left
     * Shift"), a short alias (esc, enter, shift, ctrl, alt, cmd), a Minecraft key name ({@code
     * key.keyboard.N}, {@code key.mouse.left}), {@code scancode:N} or {@code mouse:BUTTON}.
     */
    public static InputConstants.Key rawKey(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith("key.")) {
            InputConstants.Key k = InputConstants.getKey(name);
            if (!InputConstants.UNKNOWN.equals(k)) return k;
        }
        if (lower.startsWith("scancode:"))
            return InputConstants.Type.KEYBOARD.getOrCreate(Integer.parseInt(name.substring(9)));
        if (lower.startsWith("mouse:"))
            return InputConstants.Type.MOUSE.getOrCreate(button(name.substring(6)));
        String sdl = KEY_NAMES.getOrDefault(lower, name);
        int scancode = SDLKeyboard.SDL_GetScancodeFromName(sdl);
        if (scancode <= 0) throw new IllegalArgumentException("Unknown key: " + name);
        return InputConstants.Type.KEYBOARD.getOrCreate(scancode);
    }

    /** A mapping's bound key, else a raw key. {@code raw:NAME} skips mappings, e.g. raw:Left. */
    private static InputConstants.Key resolve(Minecraft mc, String name) {
        if (name.regionMatches(true, 0, "raw:", 0, 4)) return rawKey(name.substring(4));
        KeyMapping m = mapping(mc, name);
        if (m != null) {
            if (m.isUnbound())
                throw new IllegalStateException("Key mapping is unbound: " + m.getName());
            return InputConstants.getKey(m.saveString());
        }
        return rawKey(name);
    }

    private static final String[] MODS = {"shift", "ctrl", "alt", "cmd"};

    private static int modifiers(Collection<String> flags) {
        int mods = 0;
        for (String f : flags)
            mods |=
                    switch (f) {
                        case "shift" -> InputConstants.MOD_SHIFT;
                        case "ctrl", "control" -> InputConstants.MOD_CONTROL;
                        case "alt" -> InputConstants.MOD_ALT;
                        case "cmd", "super" -> InputConstants.MOD_SUPER;
                        case "px" -> 0;
                        default -> throw new IllegalArgumentException("Unknown input option: " + f);
                    };
        return mods;
    }

    /** Split "ctrl+shift+a" into modifiers and the key. */
    private static String chord(String spec, Set<String> flags) {
        // Empty parts are unknown modifiers. A spec ending in + names its key whole.
        String[] parts = spec.split("\\+", -1);
        if (parts.length == 1 || spec.endsWith("+")) return spec;
        for (int i = 0; i < parts.length - 1; i++) {
            String m = parts[i].toLowerCase(Locale.ROOT);
            if (!Arrays.asList(MODS).contains(m) && !m.equals("control") && !m.equals("super"))
                throw new IllegalArgumentException("Unknown modifier: " + parts[i]);
            flags.add(m);
        }
        return parts[parts.length - 1];
    }

    private static int keycode(int scancode, int mods) {
        try {
            int code = SDLKeyboard.SDL_GetKeyFromScancode(scancode, (short) mods, false);
            if (code != 0) return code;
        } catch (Throwable ignored) {
            // Fall through to the US layout for letters and digits.
        }
        if (scancode >= InputConstants.KEY_A && scancode <= InputConstants.KEY_Z)
            return 'a' + scancode - InputConstants.KEY_A;
        return 0;
    }

    private static void keyEvent(Minecraft mc, int scancode, int action, int mods) {
        KeyEvent e = new KeyEvent(scancode, keycode(scancode, mods), mods, false);
        mc.keyboardHandler.keyPress(mc.getWindow().handle(), action, e);
    }

    /** Send a press or release of a keyboard key or mouse button through the real handlers. */
    private static void send(Minecraft mc, InputConstants.Key key, boolean down, int mods) {
        if (key.getType() == InputConstants.Type.MOUSE) button(mc, key.getValue(), down, mods);
        else
            keyEvent(
                    mc, key.getValue(), down ? InputConstants.PRESS : InputConstants.RELEASE, mods);
    }

    // ---------------------------------------------------------------- mouse

    public static int button(String name) {
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "left", "l", "1" -> InputConstants.MOUSE_BUTTON_LEFT;
            case "middle", "m", "2" -> InputConstants.MOUSE_BUTTON_MIDDLE;
            case "right", "r", "3" -> InputConstants.MOUSE_BUTTON_RIGHT;
            case "4", "back" -> InputConstants.MOUSE_BUTTON_4;
            case "5", "forward" -> InputConstants.MOUSE_BUTTON_5;
            case "6" -> InputConstants.MOUSE_BUTTON_6;
            case "7" -> InputConstants.MOUSE_BUTTON_7;
            case "8" -> InputConstants.MOUSE_BUTTON_8;
            default -> throw new IllegalArgumentException("Unknown mouse button: " + name);
        };
    }

    private static void button(Minecraft mc, int button, boolean down, int mods) {
        mc.mouseHandler.onButton(
                mc.getWindow().handle(),
                new MouseButtonInfo(button, mods),
                down ? InputConstants.PRESS : InputConstants.RELEASE);
    }

    private static double guiX(Minecraft mc) {
        return mc.mouseHandler.getScaledXPos(mc.getWindow());
    }

    private static double guiY(Minecraft mc) {
        return mc.mouseHandler.getScaledYPos(mc.getWindow());
    }

    /**
     * Move the pointer to GUI coordinates. Focused windows dispatch hover and drag on the next
     * frame. An unfocused or hidden window never does, so deliver them to the screen directly.
     */
    private static void moveTo(Minecraft mc, double gx, double gy) {
        Window w = mc.getWindow();
        double sx = gx * w.getScreenWidth() / w.getGuiScaledWidth();
        double sy = gy * w.getScreenHeight() / w.getGuiScaledHeight();
        double fromX = guiX(mc), fromY = guiY(mc);
        mc.mouseHandler.onMove(w.handle(), sx, sy, 0, 0);
        // The first event after a reset only seeds the position.
        if (Math.abs(guiX(mc) - gx) > 1e-6 || Math.abs(guiY(mc) - gy) > 1e-6)
            mc.mouseHandler.onMove(w.handle(), sx, sy, 0, 0);
        if (mc.isWindowActive()) return;
        Screen screen = mc.gui.screen();
        if (screen == null || mc.gui.overlay() != null) return;
        double x = guiX(mc), y = guiY(mc);
        screen.mouseMoved(x, y);
        Held drag = heldButton();
        if (drag != null)
            screen.mouseDragged(
                    new MouseButtonEvent(
                            x, y, new MouseButtonInfo(drag.key.getValue(), drag.modifiers)),
                    x - fromX,
                    y - fromY);
        screen.afterMouseMove();
    }

    private static Held heldButton() {
        Held last = null;
        for (Held h : held.values()) if (h.key.getType() == InputConstants.Type.MOUSE) last = h;
        return last;
    }

    private static double[] point(Minecraft mc, double x, double y, boolean pixels) {
        if (!pixels) return new double[] {x, y};
        Window w = mc.getWindow();
        return new double[] {
            x * w.getGuiScaledWidth() / w.getWidth(), y * w.getGuiScaledHeight() / w.getHeight()
        };
    }

    // ---------------------------------------------------------------- operations

    public static JsonObject execute(Minecraft mc, String[] args) {
        if (args.length == 0) throw new IllegalArgumentException("Missing input operation");
        List<String> rest = new ArrayList<>();
        Set<String> flags = new LinkedHashSet<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (!args[0].equals("type") && a.startsWith("--") && a.length() > 2)
                flags.add(a.substring(2).toLowerCase(Locale.ROOT));
            else rest.add(a);
        }
        String op = args[0];
        JsonObject out =
                switch (op) {
                    case "press" -> press(mc, need(rest, 0, "KEY"), flags);
                    case "type" -> type(mc, String.join(" ", rest));
                    case "mouse" -> mouse(mc, rest, flags);
                    default -> throw new IllegalArgumentException("Unknown input operation: " + op);
                };
        out.addProperty("op", op);
        out.add("pointer", pointer(mc));
        out.addProperty("screen", screenName(mc));
        return out;
    }

    private static String need(List<String> rest, int i, String what) {
        if (rest.size() <= i) throw new IllegalArgumentException("Missing " + what);
        return rest.get(i);
    }

    private static JsonObject press(Minecraft mc, String spec, Set<String> flags) {
        String name = chord(spec, flags);
        int mods = modifiers(flags);
        InputConstants.Key key = resolve(mc, name);
        List<InputConstants.Key> modKeys = modifierKeys(flags);
        for (InputConstants.Key m : modKeys) send(mc, m, true, mods);
        send(mc, key, true, mods);
        send(mc, key, false, mods);
        for (int i = modKeys.size() - 1; i >= 0; i--) send(mc, modKeys.get(i), false, mods);
        JsonObject out = new JsonObject();
        out.addProperty("key", key.getName());
        return out;
    }

    /** Physical modifier presses, so screens that check held keys see them too. */
    private static List<InputConstants.Key> modifierKeys(Set<String> flags) {
        List<InputConstants.Key> keys = new ArrayList<>();
        if (flags.contains("ctrl") || flags.contains("control")) keys.add(rawKey("ctrl"));
        if (flags.contains("shift")) keys.add(rawKey("shift"));
        if (flags.contains("alt")) keys.add(rawKey("alt"));
        if (flags.contains("cmd") || flags.contains("super")) keys.add(rawKey("cmd"));
        return keys;
    }

    private static JsonObject type(Minecraft mc, String text) {
        if (text.isEmpty()) throw new IllegalArgumentException("Missing TEXT");
        mc.keyboardHandler.textInput(mc.getWindow().handle(), text);
        JsonObject out = new JsonObject();
        out.addProperty("typed", text);
        return out;
    }

    private static JsonObject mouse(Minecraft mc, List<String> rest, Set<String> flags) {
        JsonObject out = new JsonObject();
        if (rest.isEmpty()) throw new IllegalArgumentException("Expected mouse operation");
        String sub = rest.get(0);
        boolean px = flags.contains("px");
        int mods = modifiers(flags);
        switch (sub) {
            case "move" -> {
                double[] p = point(mc, num(need(rest, 1, "X")), num(need(rest, 2, "Y")), px);
                moveTo(mc, p[0], p[1]);
            }
            case "click", "down", "up" -> {
                int i = 1;
                int b = InputConstants.MOUSE_BUTTON_LEFT;
                if ((rest.size() > i && !isNumber(rest.get(i))) || rest.size() == 2)
                    b = button(rest.get(i++));
                if (rest.size() != i && rest.size() != i + 2)
                    throw new IllegalArgumentException("Expected BUTTON [X Y]");
                if (rest.size() >= i + 2) {
                    double[] p = point(mc, num(rest.get(i)), num(rest.get(i + 1)), px);
                    moveTo(mc, p[0], p[1]);
                }
                InputConstants.Key key = InputConstants.Type.MOUSE.getOrCreate(b);
                if (!sub.equals("up")) {
                    if (sub.equals("down")) held.put(key.getName(), new Held(key, mods));
                    button(mc, b, true, mods);
                }
                if (!sub.equals("down")) {
                    Held h = held.remove(key.getName());
                    button(mc, b, false, h == null ? mods : h.modifiers);
                }
                out.addProperty("button", key.getName());
            }
            case "scroll" -> {
                double v = num(need(rest, 1, "AMOUNT"));
                double h = rest.size() > 2 ? num(rest.get(2)) : 0;
                mc.mouseHandler.onScroll(mc.getWindow().handle(), h, v);
                out.addProperty("scrolled", v);
            }
            default -> throw new IllegalArgumentException("Unknown mouse operation: " + sub);
        }
        return out;
    }

    private static boolean isNumber(String s) {
        try {
            Double.parseDouble(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static double num(String s) {
        double v;
        try {
            v = Double.parseDouble(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Expected a number: " + s);
        }
        if (!Double.isFinite(v))
            throw new IllegalArgumentException("Expected a finite number: " + s);
        return v;
    }

    public static void releaseAll(Minecraft mc) {
        releaseExcept(mc, Set.of());
    }

    static void releaseExcept(Minecraft mc, Set<String> keep) {
        List<Held> all = new ArrayList<>();
        for (String key : List.copyOf(held.keySet()))
            if (!keep.contains(key)) all.add(held.remove(key));
        for (int i = all.size() - 1; i >= 0; i--)
            send(mc, all.get(i).key, false, all.get(i).modifiers);
    }

    /** Mouse buttons held for dragging. */
    public static Set<String> held() {
        return Collections.unmodifiableSet(held.keySet());
    }

    public static JsonObject pointer(Minecraft mc) {
        Window w = mc.getWindow();
        JsonObject p = new JsonObject();
        double x = guiX(mc), y = guiY(mc);
        p.addProperty("x", round(x));
        p.addProperty("y", round(y));
        p.addProperty("px", Math.round(x * w.getWidth() / w.getGuiScaledWidth()));
        p.addProperty("py", Math.round(y * w.getHeight() / w.getGuiScaledHeight()));
        p.addProperty("guiWidth", w.getGuiScaledWidth());
        p.addProperty("guiHeight", w.getGuiScaledHeight());
        p.addProperty("guiScale", w.getGuiScale());
        JsonArray h = new JsonArray();
        held.keySet().forEach(h::add);
        p.add("held", h);
        return p;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private static String screenName(Minecraft mc) {
        Screen s = mc.gui.screen();
        return s == null ? null : s.getClass().getSimpleName();
    }
}
