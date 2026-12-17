package com.nickoates.agentminecraft.mod;

import com.google.gson.*;
import com.mojang.blaze3d.platform.Window;
import java.util.*;
import java.util.function.*;
import java.util.regex.*;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;

/**
 * Game options agents commonly change. Names follow {@code options.txt} where it is readable. Game
 * options go through {@link OptionInstance#set}, so the game's own callbacks apply them, then save
 * like the options screens. HUD visibility, perspective and window size are not saved. Called only
 * from the game thread.
 */
final class Settings {
    private static final Map<String, Function<Options, OptionInstance<?>>> GAME =
            new LinkedHashMap<>();

    static {
        GAME.put("fov", Options::fov);
        GAME.put("gamma", Options::gamma);
        GAME.put("guiScale", Options::guiScale);
        GAME.put("renderDistance", Options::renderDistance);
        GAME.put("maxFps", Options::framerateLimit);
        GAME.put("graphicsPreset", Options::graphicsPreset);
        GAME.put("clouds", Options::cloudStatus);
        GAME.put("particles", Options::particles);
        GAME.put("ambientOcclusion", Options::ambientOcclusion);
        GAME.put("entityShadows", Options::entityShadows);
        GAME.put("biomeBlendRadius", Options::biomeBlendRadius);
        GAME.put("vignette", Options::vignette);
        GAME.put("bobView", Options::bobView);
        GAME.put("fovEffectScale", Options::fovEffectScale);
        GAME.put("screenEffectScale", Options::screenEffectScale);
        GAME.put("darknessEffectScale", Options::darknessEffectScale);
        GAME.put("damageTiltStrength", Options::damageTiltStrength);
        GAME.put("hideLightningFlashes", Options::hideLightningFlash);
        GAME.put("forceUnicodeFont", Options::forceUnicodeFont);
        GAME.put("chatVisibility", Options::chatVisibility);
        GAME.put("chatScale", Options::chatScale);
        GAME.put("chatOpacity", Options::chatOpacity);
        GAME.put("textBackgroundOpacity", Options::textBackgroundOpacity);
        GAME.put("attackIndicator", Options::attackIndicator);
        GAME.put("showSubtitles", Options::showSubtitles);
        GAME.put("mainHand", Options::mainHand);
        GAME.put("autoJump", Options::autoJump);
        GAME.put("toggleCrouch", Options::toggleCrouch);
        GAME.put("toggleSprint", Options::toggleSprint);
    }

    private static final List<String> CLIENT =
            List.of("language", "hideGui", "perspective", "resolution");
    private static final Pattern SIZE = Pattern.compile("([0-9]{3,5})x([0-9]{3,5})");
    // The game's smallest window, in points. Recordings allow at most 64 MiB of RGBA per frame.
    private static final int MIN_WIDTH = 320, MIN_HEIGHT = 240;
    private static final int MAX_WIDTH = 3840, MAX_HEIGHT = 2160;

    private Settings() {}

    /** Every option with its value and limits. */
    static JsonObject list(Minecraft mc) {
        JsonObject options = new JsonObject();
        for (var e : GAME.entrySet()) {
            OptionInstance<?> option = e.getValue().apply(mc.options);
            JsonObject row = new JsonObject();
            row.add("value", json(option.get()));
            limits(option, row);
            options.add(e.getKey(), row);
        }
        for (String name : CLIENT) {
            JsonObject row = new JsonObject();
            row.add("value", value(mc, name));
            switch (name) {
                case "perspective" -> row.add("values", names(List.of(CameraType.values())));
                case "resolution" -> {
                    row.addProperty("min", minimum(mc.getWindow()));
                    row.addProperty("max", MAX_WIDTH + "x" + MAX_HEIGHT);
                }
                default -> {}
            }
            options.add(name, row);
        }
        JsonObject out = new JsonObject();
        out.add("options", options);
        return out;
    }

    /** The current value. Unknown names fail before anything changes. */
    static JsonElement value(Minecraft mc, String name) {
        var game = GAME.get(name);
        if (game != null) return json(game.apply(mc.options).get());
        return switch (name) {
            case "language" -> new JsonPrimitive(mc.getLanguageManager().getSelected());
            case "hideGui" -> new JsonPrimitive(mc.gui.hud.isHidden());
            case "perspective" -> json(mc.options.getCameraType());
            case "resolution" -> {
                var w = mc.getWindow();
                yield new JsonPrimitive(w.getWidth() + "x" + w.getHeight());
            }
            default ->
                    throw new IllegalArgumentException(
                            "Unknown option " + name + ". Run options to list them.");
        };
    }

    /**
     * Applies one value. The result reports when the client has settled, so the next step sees the
     * change: language waits for the resource reload and resolution for the resized window.
     */
    static BooleanSupplier set(Minecraft mc, String name, String text, boolean recording) {
        var game = GAME.get(name);
        if (game != null) {
            apply(game.apply(mc.options), name, text);
            mc.options.save();
            return () -> true;
        }
        switch (name) {
            case "language" -> {
                var languages = mc.getLanguageManager();
                String code = text.toLowerCase(Locale.ROOT);
                if (languages.getLanguage(code) == null)
                    throw new IllegalArgumentException(
                            "Unknown language " + text + ". Expected a code such as en_us.");
                if (code.equals(languages.getSelected())) return () -> true;
                languages.setSelected(code);
                mc.options.languageCode = code;
                var reload = mc.reloadResourcePacks();
                mc.options.save();
                return () -> reload.isDone() && mc.gui.overlay() == null;
            }
            case "hideGui" -> {
                if (bool(name, text) != mc.gui.hud.isHidden()) mc.gui.hud.toggle();
            }
            case "perspective" -> {
                CameraType before = mc.options.getCameraType();
                CameraType after = choose(name, text, List.of(CameraType.values()));
                mc.options.setCameraType(after);
                // Match the perspective key, which also swaps spectator post effects.
                if (before.isFirstPerson() != after.isFirstPerson())
                    mc.gameRenderer.checkEntityPostEffect(
                            after.isFirstPerson() ? mc.getCameraEntity() : null);
            }
            case "resolution" -> {
                var window = mc.getWindow();
                double density = density(window);
                Matcher m = SIZE.matcher(text);
                int width = m.matches() ? Integer.parseInt(m.group(1)) : 0;
                int height = m.matches() ? Integer.parseInt(m.group(2)) : 0;
                // The window takes whole points, so a high-density display rounds the size.
                int points = (int) Math.round(width / density),
                        lines = (int) Math.round(height / density);
                if (points < MIN_WIDTH
                        || lines < MIN_HEIGHT
                        || width > MAX_WIDTH
                        || height > MAX_HEIGHT)
                    throw new IllegalArgumentException(
                            "Expected resolution WIDTHxHEIGHT from "
                                    + minimum(window)
                                    + " to "
                                    + MAX_WIDTH
                                    + "x"
                                    + MAX_HEIGHT);
                if (window.getScreenWidth() == points && window.getScreenHeight() == lines)
                    return () -> true;
                // A recording keeps one frame size and fails if the window changes.
                if (recording)
                    throw new IllegalStateException(
                            "Recording active. Run record stop before changing resolution.");
                window.setWindowed(points, lines);
                long until = Bridge.tick + 40;
                return () -> {
                    if (window.getScreenWidth() == points && window.getScreenHeight() == lines)
                        return true;
                    if (Bridge.tick < until) return false;
                    throw new IllegalStateException(
                            "Resolution stayed at "
                                    + value(mc, name).getAsString()
                                    + ". The display may limit the window size.");
                };
            }
            default -> value(mc, name);
        }
        return () -> true;
    }

    /** Framebuffer pixels per window point. Screenshots and recordings use pixels. */
    private static double density(Window window) {
        return window.getScreenWidth() > 0
                ? window.getWidth() / (double) window.getScreenWidth()
                : 1;
    }

    private static String minimum(Window window) {
        double density = density(window);
        return Math.round(MIN_WIDTH * density) + "x" + Math.round(MIN_HEIGHT * density);
    }

    // The value's runtime type matches the option's own type parameter.
    @SuppressWarnings("unchecked")
    private static <T> void apply(OptionInstance<T> option, String name, String text) {
        T current = option.get();
        T value =
                (T)
                        switch (current) {
                            case Boolean b -> bool(name, text);
                            case Integer i -> {
                                try {
                                    yield Integer.parseInt(text);
                                } catch (NumberFormatException e) {
                                    throw invalid(option, name);
                                }
                            }
                            case Double d -> {
                                double n;
                                try {
                                    n = Double.parseDouble(text);
                                } catch (NumberFormatException e) {
                                    throw invalid(option, name);
                                }
                                if (!Double.isFinite(n)) throw invalid(option, name);
                                yield n;
                            }
                            case Enum<?> e -> {
                                for (Enum<?> c : e.getDeclaringClass().getEnumConstants())
                                    if (c.name().equalsIgnoreCase(text)) yield c;
                                throw invalid(option, name);
                            }
                            default ->
                                    throw new IllegalStateException(
                                            "Unsupported option type for " + name);
                        };
        // The game silently resets or clamps an invalid value, so check it first.
        if (!option.values().validateValue(value).equals(Optional.of(value)))
            throw invalid(option, name);
        option.set(value);
    }

    private static IllegalArgumentException invalid(OptionInstance<?> option, String name) {
        JsonObject row = new JsonObject();
        limits(option, row);
        String expected =
                row.has("values")
                        ? "one of " + String.join(", ", strings(row.getAsJsonArray("values")))
                        : "from " + row.get("min") + " to " + row.get("max");
        if (row.has("step")) expected += " in steps of " + row.get("step");
        return new IllegalArgumentException("Expected " + name + " " + expected);
    }

    private static List<String> strings(JsonArray array) {
        List<String> out = new ArrayList<>();
        array.forEach(e -> out.add(e.getAsString()));
        return out;
    }

    /** Slider bounds come from the game, so they track memory and window limits. */
    private static <T> void limits(OptionInstance<T> option, JsonObject row) {
        T current = option.get();
        if (current instanceof Boolean) return;
        switch (option.values()) {
            case OptionInstance.SliderableEnum<T> s -> row.add("values", names(s.values()));
            case OptionInstance.CycleableValueSet<T> s when !(current instanceof Integer) ->
                    row.add("values", names(s.valueListSupplier().getSelectedList()));
            case OptionInstance.SliderableValueSet<T> s -> {
                T min = s.fromSliderValue(0), max = s.fromSliderValue(1);
                row.add("min", json(min));
                row.add("max", json(max));
                if (min instanceof Integer low
                        && s.next(min).orElse(min) instanceof Integer next
                        && next - low > 1) row.addProperty("step", next - low);
            }
            default -> {}
        }
    }

    private static JsonArray names(List<?> values) {
        JsonArray out = new JsonArray();
        values.forEach(v -> out.add(json(v)));
        return out;
    }

    private static JsonElement json(Object value) {
        return switch (value) {
            case Boolean b -> new JsonPrimitive(b);
            case Number n -> new JsonPrimitive(n);
            case Enum<?> e -> new JsonPrimitive(e.name().toLowerCase(Locale.ROOT));
            default -> new JsonPrimitive(value.toString());
        };
    }

    private static boolean bool(String name, String text) {
        return switch (text) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Expected " + name + " true or false");
        };
    }

    private static <E extends Enum<E>> E choose(String name, String text, List<E> values) {
        for (E e : values) if (e.name().equalsIgnoreCase(text)) return e;
        List<String> names = new ArrayList<>();
        values.forEach(v -> names.add(v.name().toLowerCase(Locale.ROOT)));
        throw new IllegalArgumentException(
                "Expected " + name + " one of " + String.join(", ", names));
    }
}
