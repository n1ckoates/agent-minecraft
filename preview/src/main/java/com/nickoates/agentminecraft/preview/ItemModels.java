package com.nickoates.agentminecraft.preview;

import com.google.gson.*;

import java.awt.image.*;
import java.io.*;
import java.util.*;

import javax.imageio.ImageIO;

/**
 * Resolves 26.4 item definitions and models into textured quads. Package-private half of {@link
 * ItemRenderer}; knows nothing about cameras or pixels.
 */
final class ItemModels {
    /** The state an item definition may ask about. Everything else reads as an idle, plain stack. */
    record Context(String display, double cooldown, boolean flag) {}

    /** First frame of a texture as ARGB. */
    record Texture(int w, int h, int[] argb) {
        int at(int x, int y) {
            return argb[y * w + x];
        }
    }

    /**
     * One face. Corners run anticlockwise seen from outside; UVs are fractions of the texture. The
     * normal is in model space and is separate from the corners because the game snaps it to an axis.
     */
    record Quad(
            double[][] p,
            double[][] uv,
            double[] normal,
            Texture texture,
            int tint,
            int emission,
            boolean culled) {}

    /** A model ready to pose: {@code display} then {@code local} apply to its 0..1 block space. */
    record Layer(
            String model, List<Quad> quads, JsonObject display, boolean sideLit, double[] local, boolean skull) {}

    private static final Set<String> CONDITIONS =
            Set.of(
                    "custom_model_data", "using_item", "broken", "damaged", "fishing_rod/cast",
                    "has_component", "bundle/has_selected_item", "selected", "carried", "extended_view",
                    "keybind_down", "view_entity", "component");
    private static final Set<String> RANGES =
            Set.of(
                    "custom_model_data", "bundle/fullness", "damage", "cooldown", "time", "compass",
                    "crossbow/pull", "use_cycle", "use_duration", "count");
    private static final Map<String, String> SELECTS = new HashMap<>();

    static {
        for (String s :
                List.of(
                        "custom_model_data", "trim_material", "block_state", "local_time",
                        "context_entity_type", "component")) SELECTS.put(s, null);
        SELECTS.put("main_hand", "right");
        SELECTS.put("charge_type", "none");
        SELECTS.put("context_dimension", "minecraft:overworld");
    }

    private static final String[] FACES = {"down", "up", "north", "south", "west", "east"};
    private static final double[][] AXES = {
        {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}
    };
    // Top-left, bottom-left, bottom-right, top-right of each face, seen from outside.
    private static final int[][][] CORNERS = {
        {{0, 0, 1}, {0, 0, 0}, {1, 0, 0}, {1, 0, 1}},
        {{0, 1, 0}, {0, 1, 1}, {1, 1, 1}, {1, 1, 0}},
        {{1, 1, 0}, {1, 0, 0}, {0, 0, 0}, {0, 1, 0}},
        {{0, 1, 1}, {0, 0, 1}, {1, 0, 1}, {1, 1, 1}},
        {{0, 1, 0}, {0, 0, 0}, {0, 0, 1}, {0, 1, 1}},
        {{1, 1, 1}, {1, 0, 1}, {1, 0, 0}, {1, 1, 0}}
    };

    private final Assets assets;
    private final Map<String, Texture> textures = new HashMap<>();
    /** Each reason a preview fell back to the checkerboard, reported once on stderr. */
    final Set<String> warnings = new LinkedHashSet<>();

    ItemModels(Assets assets) {
        this.assets = assets;
    }

    /** Whether the item asks to spill out of its inventory slot. */
    boolean oversized(String id) throws IOException {
        JsonObject item = assets.json("items", id);
        return item != null && flag(item, "oversized_in_gui");
    }

    List<Layer> item(String id, Context context) throws IOException {
        JsonObject item = assets.json("items", id);
        if (item == null) {
            String hint = "";
            for (String raw : List.of(id, inFolder(id, "item/"), inFolder(id, "block/")))
                if (assets.json("models", raw) != null) {
                    hint = "; model '" + raw + "' exists, so render that as a raw model";
                    break;
                }
            throw new FileNotFoundException("No item definition 'items/" + id + "'" + hint);
        }
        if (!item.has("model")) throw new IOException("Item definition '" + id + "' has no model");
        List<Layer> out = new ArrayList<>();
        resolve(item.getAsJsonObject("model"), context, identity(), out);
        return out;
    }

    Layer raw(String id) throws IOException {
        return model(id, List.of(), identity());
    }

    private static String inFolder(String id, String folder) {
        int colon = id.indexOf(':') + 1;
        return id.substring(0, colon) + folder + id.substring(colon);
    }

    private void resolve(JsonObject node, Context c, double[] parent, List<Layer> out) throws IOException {
        double[] local =
                node.has("transformation") ? multiply(parent, transformation(node.get("transformation"))) : parent;
        String type = bare(string(node, "type"));
        switch (type) {
            case "empty" -> {}
            case "model" -> {
                List<Integer> tints = new ArrayList<>();
                if (node.has("tints"))
                    for (JsonElement t : node.getAsJsonArray("tints")) tints.add(tint(t.getAsJsonObject()));
                out.add(model(string(node, "model"), tints, local));
            }
            case "composite" -> {
                for (JsonElement m : node.getAsJsonArray("models")) resolve(m.getAsJsonObject(), c, local, out);
            }
            case "condition" -> {
                String property = known(node, CONDITIONS);
                boolean on = property.equals("custom_model_data") && number(node, "index", 0) == 0 && c.flag;
                resolve(node.getAsJsonObject(on ? "on_true" : "on_false"), c, local, out);
            }
            case "range_dispatch" -> range(node, c, local, out);
            case "select" -> select(node, c, local, out);
            case "special" -> out.add(special(node, local));
            case "bundle/selected_item" -> {} // An idle bundle shows no selection.
            default -> throw new UnsupportedOperationException("Unsupported item model type '" + type + "'");
        }
    }

    private void range(JsonObject node, Context c, double[] local, List<Layer> out) throws IOException {
        String property = known(node, RANGES);
        double value =
                switch (property) {
                    case "cooldown" -> c.cooldown;
                    case "count" -> !node.has("normalize") || flag(node, "normalize") ? 1 / 64.0 : 1;
                    default -> 0;
                };
        value *= number(node, "scale", 1);
        JsonObject chosen = null;
        double best = Double.NEGATIVE_INFINITY;
        for (JsonElement e : node.getAsJsonArray("entries")) {
            double threshold = number(e.getAsJsonObject(), "threshold", 0);
            // The client compares floats; matching that keeps exact thresholds on the right side.
            if ((float) threshold <= (float) value && threshold >= best) {
                best = threshold;
                chosen = e.getAsJsonObject().getAsJsonObject("model");
            }
        }
        if (chosen == null) chosen = node.getAsJsonObject("fallback");
        if (chosen == null) throw new IOException("No '" + property + "' entry for " + value + " and no fallback");
        resolve(chosen, c, local, out);
    }

    private void select(JsonObject node, Context c, double[] local, List<Layer> out) throws IOException {
        String property = bare(string(node, "property"));
        String value;
        if (property.equals("display_context")) value = c.display;
        else if (SELECTS.containsKey(property)) value = SELECTS.get(property);
        else throw new UnsupportedOperationException("Unsupported select property '" + property + "'");
        for (JsonElement e : node.getAsJsonArray("cases")) {
            JsonObject option = e.getAsJsonObject();
            JsonElement when = option.get("when");
            for (JsonElement w : when.isJsonArray() ? when.getAsJsonArray() : List.of(when))
                if (value != null && w.isJsonPrimitive() && bare(w.getAsString()).equals(bare(value))) {
                    resolve(option.getAsJsonObject("model"), c, local, out);
                    return;
                }
        }
        if (!node.has("fallback"))
            throw new IOException("No case for " + property + "=" + value + " and no fallback");
        resolve(node.getAsJsonObject("fallback"), c, local, out);
    }

    private static String known(JsonObject node, Set<String> names) {
        String property = bare(string(node, "property"));
        if (!names.contains(property))
            throw new UnsupportedOperationException("Unsupported item property '" + property + "'");
        return property;
    }

    private int tint(JsonObject node) throws IOException {
        String type = bare(string(node, "type"));
        switch (type) {
            case "constant":
                return color(node.get("value"));
            case "dye", "firework", "potion", "map_color", "team", "custom_model_data":
                return node.has("default") ? color(node.get("default")) : 0xffffff;
            case "grass":
                double t = Math.clamp(number(node, "temperature", .5), 0, 1);
                double d = Math.clamp(number(node, "downfall", 1), 0, 1) * t;
                Texture map = texture("minecraft:colormap/grass");
                return map.at((int) ((1 - t) * (map.w - 1)), (int) ((1 - d) * (map.h - 1))) & 0xffffff;
            default:
                throw new UnsupportedOperationException("Unsupported tint source '" + type + "'");
        }
    }

    private static int color(JsonElement value) {
        if (!value.isJsonArray()) return value.getAsInt() & 0xffffff;
        int rgb = 0;
        for (int i = 0; i < 3; i++)
            rgb = rgb << 8 | (int) Math.round(Math.clamp(value.getAsJsonArray().get(i).getAsDouble(), 0, 1) * 255);
        return rgb;
    }

    // ---- models

    private Layer model(String id, List<Integer> tints, double[] local) throws IOException {
        JsonObject slots = new JsonObject();
        JsonObject display = new JsonObject();
        JsonArray elements = null;
        String light = null;
        boolean generated = false;
        Set<String> seen = new LinkedHashSet<>();
        for (String at = id; at != null; ) {
            String name = bare(at);
            if (name.equals("builtin/generated")) {
                generated = true;
                if (light == null) light = "front";
                break;
            }
            if (name.equals("builtin/missing")) throw new IOException("Model '" + id + "' is the missing model");
            if (!seen.add(Assets.id(at))) throw new IOException("Model parent loop: " + seen);
            JsonObject json = assets.json("models", at);
            if (json == null)
                throw new FileNotFoundException(
                        "No model 'models/" + at + "'" + (at.equals(id) ? "" : ", an ancestor of '" + id + "'"));
            inherit(slots, json.getAsJsonObject("textures"));
            inherit(display, json.getAsJsonObject("display"));
            if (elements == null) elements = json.getAsJsonArray("elements");
            if (light == null && json.has("gui_light")) light = json.get("gui_light").getAsString();
            at = json.has("parent") ? json.get("parent").getAsString() : null;
        }
        List<Quad> quads = new ArrayList<>();
        if (elements != null)
            for (JsonElement e : elements) element(quads, e.getAsJsonObject(), slots, tints, id);
        else if (generated)
            for (int i = 0; slots.has("layer" + i); i++)
                sprite(quads, slot(slots, "#layer" + i, id), i, i < tints.size() ? tints.get(i) : 0xffffff);
        return new Layer(id, quads, display, !"front".equals(light), local, false);
    }

    private static void inherit(JsonObject child, JsonObject parent) {
        if (parent != null)
            for (var e : parent.entrySet()) if (!child.has(e.getKey())) child.add(e.getKey(), e.getValue());
    }

    private void element(List<Quad> out, JsonObject e, JsonObject slots, List<Integer> tints, String model)
            throws IOException {
        double[][] box = {vector(e.get("from")), vector(e.get("to"))};
        double[] spin = identity();
        if (e.has("rotation")) {
            JsonObject r = e.getAsJsonObject("rotation");
            double x = number(r, "x", 0), y = number(r, "y", 0), z = number(r, "z", 0);
            if (r.has("axis"))
                switch (r.get("axis").getAsString()) {
                    case "x" -> x = number(r, "angle", 0);
                    case "y" -> y = number(r, "angle", 0);
                    default -> z = number(r, "angle", 0);
                }
            double[] turn = multiply(multiply(rotate(0, 0, z), rotate(0, y, 0)), rotate(x, 0, 0));
            if (flag(r, "rescale")) {
                double[] s = new double[3];
                for (int i = 0; i < 3; i++)
                    s[i] = 1 / Math.max(Math.abs(turn[i]), Math.max(Math.abs(turn[4 + i]), Math.abs(turn[8 + i])));
                turn = multiply(turn, scale(s[0], s[1], s[2]));
            }
            double[] o = vector(r.get("origin"));
            spin =
                    multiply(
                            translate(o[0] / 16, o[1] / 16, o[2] / 16),
                            multiply(turn, translate(-o[0] / 16, -o[1] / 16, -o[2] / 16)));
        }
        int override = -1;
        if (e.has("shade_direction_override"))
            override = List.of(FACES).indexOf(e.get("shade_direction_override").getAsString());
        JsonObject faces = e.getAsJsonObject("faces");
        for (int f = 0; f < 6; f++) {
            if (!faces.has(FACES[f])) continue;
            JsonObject face = faces.getAsJsonObject(FACES[f]);
            double[] uv = face.has("uv") ? vector(face.get("uv")) : defaultUv(f, box[0], box[1]);
            int turns = (int) number(face, "rotation", 0) / 90 & 3;
            int index = (int) number(face, "tintindex", -1);
            double[][] p = new double[4][], st = new double[4][];
            for (int i = 0; i < 4; i++) {
                int[] c = CORNERS[f][i];
                p[i] = apply(spin, box[c[0]][0] / 16, box[c[1]][1] / 16, box[c[2]][2] / 16);
                int k = i + turns & 3;
                st[i] = new double[] {uv[k < 2 ? 0 : 2] / 16, uv[k == 0 || k == 3 ? 1 : 3] / 16};
            }
            out.add(
                    new Quad(
                            p,
                            st,
                            override >= 0 ? AXES[override] : snap(p),
                            slot(slots, "#" + string(face, "texture").replaceFirst("^#", ""), model),
                            index >= 0 && index < tints.size() ? tints.get(index) : 0xffffff,
                            (int) number(e, "light_emission", 0),
                            true));
        }
    }

    private static double[] defaultUv(int face, double[] a, double[] b) {
        return switch (face) {
            case 0 -> new double[] {a[0], 16 - b[2], b[0], 16 - a[2]};
            case 1 -> new double[] {a[0], a[2], b[0], b[2]};
            case 2 -> new double[] {16 - b[0], 16 - b[1], 16 - a[0], 16 - a[1]};
            case 3 -> new double[] {a[0], 16 - b[1], b[0], 16 - a[1]};
            case 4 -> new double[] {a[2], 16 - b[1], b[2], 16 - a[1]};
            default -> new double[] {16 - b[2], 16 - b[1], 16 - a[2], 16 - a[1]};
        };
    }

    /** The game lights a face by whichever axis its geometric normal is nearest. */
    private static double[] snap(double[][] p) {
        double[] n = cross(p);
        double[] best = AXES[1];
        double most = 0;
        for (double[] axis : AXES) {
            double d = n[0] * axis[0] + n[1] * axis[1] + n[2] * axis[2];
            if (d > most + 1e-9) {
                most = d;
                best = axis;
            }
        }
        return best;
    }

    /** ItemModelGenerator: a front, a back, and an edge wherever an opaque pixel meets a clear one. */
    private static void sprite(List<Quad> out, Texture t, int layer, int tint) {
        double lo = (7.5 - layer * .001) / 16, hi = (8.5 + layer * .001) / 16;
        // The client draws the whole square; trimming it to the art lets small sprites fill a turntable.
        int x0 = t.w, y0 = t.h, x1 = 0, y1 = 0;
        for (int i = 0; i < t.w * t.h; i++) {
            if (t.argb[i] >>> 24 == 0) continue;
            x0 = Math.min(x0, i % t.w);
            x1 = Math.max(x1, i % t.w + 1);
            y0 = Math.min(y0, i / t.w);
            y1 = Math.max(y1, i / t.w + 1);
        }
        if (x0 >= x1) return;
        flat(out, t, 3, x0, y0, x1, y1, lo, hi, tint);
        flat(out, t, 2, x0, y0, x1, y1, lo, hi, tint);
        for (int y = 0; y < t.h; y++)
            for (int x = 0; x < t.w; x++) {
                if (clear(t, x, y)) continue;
                if (clear(t, x, y - 1)) flat(out, t, 1, x, y, x + 1, y + 1, lo, hi, tint);
                if (clear(t, x, y + 1)) flat(out, t, 0, x, y, x + 1, y + 1, lo, hi, tint);
                if (clear(t, x - 1, y)) flat(out, t, 4, x, y, x + 1, y + 1, lo, hi, tint);
                if (clear(t, x + 1, y)) flat(out, t, 5, x, y, x + 1, y + 1, lo, hi, tint);
            }
    }

    private static boolean clear(Texture t, int x, int y) {
        return x < 0 || y < 0 || x >= t.w || y >= t.h || t.at(x, y) >>> 24 == 0;
    }

    private static void flat(
            List<Quad> out, Texture t, int face, int x0, int y0, int x1, int y1, double lo, double hi, int tint) {
        double[][] box = {
            {(double) x0 / t.w, 1 - (double) y1 / t.h, lo}, {(double) x1 / t.w, 1 - (double) y0 / t.h, hi}
        };
        double[][] p = new double[4][], uv = new double[4][];
        for (int i = 0; i < 4; i++) {
            int[] c = CORNERS[face][i];
            p[i] = new double[] {box[c[0]][0], box[c[1]][1], box[c[2]][2]};
            // An edge is one texel of colour; sampling its middle avoids the clear neighbour.
            uv[i] =
                    face == 2 || face == 3
                            ? new double[] {p[i][0], 1 - p[i][1]}
                            : new double[] {(x0 + .5) / t.w, (y0 + .5) / t.h};
        }
        out.add(new Quad(p, uv, AXES[face], t, tint, 0, true));
    }

    // ---- block-entity style models, which live in client code rather than in JSON

    private Layer special(JsonObject node, double[] local) throws IOException {
        Layer base = model(string(node, "base"), List.of(), local);
        JsonObject m = node.getAsJsonObject("model");
        String type = bare(string(m, "type"));
        List<Quad> q = new ArrayList<>();
        boolean skull = false;
        switch (type) {
            case "chest" -> {
                Texture t = texture(inFolder(string(m, "texture"), "entity/chest/"));
                double lid = -Math.toRadians(90) * number(m, "openness", 0);
                if (lid != 0) throw new UnsupportedOperationException("Open chest item models are unsupported");
                box(q, t, 64, 64, 0, 19, 1, 0, 1, 14, 10, 14, 0, false);
                box(q, t, 64, 64, 0, 0, 1, 9, 1, 14, 5, 14, 0, false);
                box(q, t, 64, 64, 0, 0, 7, 7, 15, 2, 4, 1, 0, false);
            }
            case "shulker_box" -> {
                Texture t = texture(inFolder(string(m, "texture"), "entity/shulker/"));
                if (number(m, "openness", 0) != 0)
                    throw new UnsupportedOperationException("Open shulker item models are unsupported");
                box(q, t, 64, 64, 0, 0, -8, 8, -8, 16, 12, 16, 0, false);
                box(q, t, 64, 64, 0, 28, -8, 16, -8, 16, 8, 16, 0, false);
            }
            case "shield" -> {
                Texture t = texture("minecraft:entity/shield/shield_base_nopattern");
                box(q, t, 64, 64, 0, 0, -6, -11, -2, 12, 22, 1, 0, false);
                box(q, t, 64, 64, 26, 0, -1, -3, -1, 2, 6, 6, 0, false);
            }
            case "trident" -> {
                Texture t = texture("minecraft:entity/trident/trident");
                box(q, t, 32, 32, 0, 6, -.5, 2, -.5, 1, 25, 1, 0, false);
                box(q, t, 32, 32, 4, 0, -1.5, 0, -.5, 3, 2, 1, 0, false);
                box(q, t, 32, 32, 4, 3, -2.5, -3, -.5, 1, 4, 1, 0, false);
                box(q, t, 32, 32, 0, 0, -.5, -4, -.5, 1, 4, 1, 0, false);
                box(q, t, 32, 32, 4, 3, 1.5, -3, -.5, 1, 4, 1, 0, true);
            }
            case "head", "player_head" -> {
                String kind = type.equals("player_head") ? "player" : bare(string(m, "kind"));
                String texture =
                        switch (kind) {
                            case "player" -> "entity/player/wide/steve";
                            case "skeleton" -> "entity/skeleton/skeleton";
                            case "wither_skeleton" -> "entity/skeleton/wither_skeleton";
                            case "zombie" -> "entity/zombie/zombie";
                            case "creeper" -> "entity/creeper/creeper";
                            default -> throw new UnsupportedOperationException("Unsupported head kind '" + kind + "'");
                        };
                if (m.has("texture")) texture = inFolder(string(m, "texture"), "entity/");
                boolean humanoid = kind.equals("player") || kind.equals("zombie");
                Texture t = texture(texture);
                box(q, t, 64, humanoid ? 64 : 32, 0, 0, -4, -8, -4, 8, 8, 8, 0, false);
                if (humanoid) box(q, t, 64, 64, 32, 0, -4, -8, -4, 8, 8, 8, .25, false);
                skull = true;
            }
            default ->
                    throw new UnsupportedOperationException(
                            "Special item model '"
                                    + type
                                    + "' is drawn by client code and is unsupported (supported: chest, shulker_box,"
                                    + " shield, trident, head, player_head)");
        }
        return new Layer(base.model + " + " + type, q, base.display, base.sideLit, local, skull);
    }

    /**
     * One ModelPart cube, in sixteenths, with the standard entity texture unwrap. {@code grow}
     * inflates the geometry but not the texture, and marks an overlay that is visible from behind.
     */
    static void box(
            List<Quad> out, Texture t, int tw, int th, double u, double v, double x, double y, double z, double w,
            double h, double d, double grow, boolean mirror) {
        double x0 = (x - grow) / 16, x1 = (x + w + grow) / 16;
        double y0 = (y - grow) / 16, y1 = (y + h + grow) / 16;
        double z0 = (z - grow) / 16, z1 = (z + d + grow) / 16;
        if (mirror) {
            double swap = x0;
            x0 = x1;
            x1 = swap;
        }
        double[] a = {x0, y0, z0}, b = {x1, y0, z0}, c = {x1, y1, z0}, e = {x0, y1, z0};
        double[] f = {x0, y0, z1}, g = {x1, y0, z1}, i = {x1, y1, z1}, j = {x0, y1, z1};
        double[][][] faces = {{g, f, a, b}, {c, e, j, i}, {a, f, j, e}, {b, a, e, c}, {g, b, c, i}, {f, g, i, j}};
        double[][] uv = {
            {u + d, v, u + d + w, v + d},
            {u + d + w, v + d, u + d + w + w, v},
            {u, v + d, u + d, v + d + h},
            {u + d, v + d, u + d + w, v + d + h},
            {u + d + w, v + d, u + d + w + d, v + d + h},
            {u + d + w + d, v + d, u + d + w + d + w, v + d + h}
        };
        for (int k = 0; k < 6; k++) {
            double[][] p = faces[k];
            double l = uv[k][0] / tw, m = uv[k][1] / th, r = uv[k][2] / tw, n = uv[k][3] / th;
            double[][] st = {{r, m}, {l, m}, {l, n}, {r, n}};
            if (mirror) {
                p = new double[][] {p[3], p[2], p[1], p[0]};
                st = new double[][] {st[3], st[2], st[1], st[0]};
            }
            out.add(new Quad(p, st, snap(p), t, 0xffffff, 0, grow == 0));
        }
    }

    // ---- textures

    private Texture slot(JsonObject slots, String reference, String model) throws IOException {
        String at = reference;
        for (int i = 0; at.startsWith("#"); i++) {
            JsonElement next = slots.get(at.substring(1));
            if (next == null || i > 32) {
                warn(
                        "model '" + model + "' "
                                + (next == null
                                        ? "has no texture for " + at
                                        : "has an alias cycle through " + reference)
                                + (at.equals(reference) ? "" : " (via " + reference + ")")
                                + "; drawing the missing-texture checkerboard");
                return missing();
            }
            at = next.isJsonObject() ? string(next.getAsJsonObject(), "sprite") : next.getAsString();
        }
        return texture(at);
    }

    private void warn(String message) {
        if (warnings.add(message)) System.err.println("preview: warning: " + message);
    }

    Texture texture(String id) throws IOException {
        Texture cached = textures.get(id);
        if (cached == null) textures.put(id, cached = load(id));
        return cached;
    }

    private Texture load(String id) throws IOException {
        byte[] bytes = assets.read("textures", id, ".png");
        if (bytes == null) {
            warn("missing texture '" + Assets.id(id) + "'; drawing the missing-texture checkerboard");
            return missing();
        }
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
        if (image == null) throw new IOException("Unreadable texture '" + id + "'");
        int w = image.getWidth(), h = image.getHeight(), top = 0, left = 0, fw = w, fh = h;
        byte[] meta = assets.read("textures", id, ".png.mcmeta");
        if (meta != null) {
            JsonObject root =
                    JsonParser.parseString(new String(meta, java.nio.charset.StandardCharsets.UTF_8))
                            .getAsJsonObject();
            if (root.has("animation")) {
                JsonObject a = root.getAsJsonObject("animation");
                int side = Math.min(w, h);
                fw = (int) number(a, "width", a.has("height") ? w : side);
                fh = (int) number(a, "height", a.has("width") ? h : side);
                int first = 0;
                if (a.has("frames") && !a.getAsJsonArray("frames").isEmpty()) {
                    JsonElement f = a.getAsJsonArray("frames").get(0);
                    first = f.isJsonObject() ? (int) number(f.getAsJsonObject(), "index", 0) : f.getAsInt();
                }
                left = first % (w / fw) * fw;
                top = first / (w / fw) * fh;
            }
        }
        // ImageIO gamma-converts grey PNGs in getRGB, so read those samples directly.
        Raster raster = image.getRaster();
        boolean grey = !(image.getColorModel() instanceof IndexColorModel) && raster.getNumBands() <= 2;
        int bits = raster.getSampleModel().getSampleSize(0);
        int[] argb = new int[fw * fh];
        for (int y = 0; y < fh; y++)
            for (int x = 0; x < fw; x++) {
                if (grey) {
                    int l = raster.getSample(left + x, top + y, 0) * 255 / ((1 << bits) - 1);
                    int alpha =
                            raster.getNumBands() == 2
                                    ? raster.getSample(left + x, top + y, 1) * 255 / ((1 << bits) - 1)
                                    : 255;
                    argb[y * fw + x] = alpha << 24 | l * 0x010101;
                } else argb[y * fw + x] = image.getRGB(left + x, top + y);
            }
        return new Texture(fw, fh, argb);
    }

    /** The client's magenta and black check, so a broken reference is as obvious here as in game. */
    static Texture missing() {
        int[] p = new int[256];
        for (int i = 0; i < 256; i++) p[i] = (i % 16 < 8) == (i / 16 < 8) ? 0xff000000 : 0xfff800f8;
        return new Texture(16, 16, p);
    }

    // ---- JSON and matrices. Matrices are 4x4, row-major, acting on column vectors.

    static String bare(String id) {
        return id.startsWith("minecraft:") ? id.substring(10) : id;
    }

    private static String string(JsonObject o, String key) {
        if (!o.has(key)) throw new IllegalArgumentException("Missing '" + key + "' in " + brief(o));
        return o.get(key).getAsString();
    }

    private static String brief(JsonObject o) {
        String s = o.toString();
        return s.length() < 160 ? s : s.substring(0, 157) + "...";
    }

    private static double number(JsonObject o, String key, double fallback) {
        return o.has(key) ? o.get(key).getAsDouble() : fallback;
    }

    private static boolean flag(JsonObject o, String key) {
        return o.has(key) && o.get(key).getAsBoolean();
    }

    private static double[] vector(JsonElement e) {
        JsonArray a = e.getAsJsonArray();
        double[] v = new double[a.size()];
        for (int i = 0; i < v.length; i++) v[i] = a.get(i).getAsDouble();
        return v;
    }

    private static double[] transformation(JsonElement e) {
        if (e.isJsonArray()) return vector(e); // Sixteen numbers, row-major.
        JsonObject o = e.getAsJsonObject();
        double[] t = o.has("translation") ? vector(o.get("translation")) : new double[3];
        double[] s = o.has("scale") ? vector(o.get("scale")) : new double[] {1, 1, 1};
        return multiply(
                multiply(translate(t[0], t[1], t[2]), quaternion(o.get("left_rotation"))),
                multiply(scale(s[0], s[1], s[2]), quaternion(o.get("right_rotation"))));
    }

    private static double[] quaternion(JsonElement e) {
        if (e == null) return identity();
        double x, y, z, w;
        if (e.isJsonObject()) {
            double half = number(e.getAsJsonObject(), "angle", 0) / 2;
            double[] axis = vector(e.getAsJsonObject().get("axis"));
            x = axis[0] * Math.sin(half);
            y = axis[1] * Math.sin(half);
            z = axis[2] * Math.sin(half);
            w = Math.cos(half);
        } else {
            double[] q = vector(e);
            x = q[0];
            y = q[1];
            z = q[2];
            w = q[3];
        }
        double n = Math.sqrt(x * x + y * y + z * z + w * w);
        x /= n;
        y /= n;
        z /= n;
        w /= n;
        return new double[] {
            1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w), 0,
            2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w), 0,
            2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y), 0,
            0, 0, 0, 1
        };
    }

    /** ItemTransform.apply for a right-hand context, ending at the model's own corner origin. */
    static double[] display(JsonObject displays, String context) {
        JsonObject o = displays.has(context) ? displays.getAsJsonObject(context) : new JsonObject();
        double[] r = o.has("rotation") ? vector(o.get("rotation")) : new double[3];
        double[] t = o.has("translation") ? vector(o.get("translation")) : new double[3];
        double[] s = o.has("scale") ? vector(o.get("scale")) : new double[] {1, 1, 1};
        for (int i = 0; i < 3; i++) {
            t[i] = Math.clamp(t[i], -80, 80) / 16;
            s[i] = Math.clamp(s[i], -4, 4);
        }
        return multiply(
                multiply(translate(t[0], t[1], t[2]), rotate(r[0], r[1], r[2])),
                multiply(scale(s[0], s[1], s[2]), translate(-.5, -.5, -.5)));
    }

    static double[] identity() {
        return scale(1, 1, 1);
    }

    static double[] scale(double x, double y, double z) {
        return new double[] {x, 0, 0, 0, 0, y, 0, 0, 0, 0, z, 0, 0, 0, 0, 1};
    }

    static double[] translate(double x, double y, double z) {
        return new double[] {1, 0, 0, x, 0, 1, 0, y, 0, 0, 1, z, 0, 0, 0, 1};
    }

    /** Degrees; JOML's rotationXYZ, so z acts first. */
    static double[] rotate(double x, double y, double z) {
        double a = Math.cos(Math.toRadians(x)), b = Math.sin(Math.toRadians(x));
        double c = Math.cos(Math.toRadians(y)), d = Math.sin(Math.toRadians(y));
        double e = Math.cos(Math.toRadians(z)), f = Math.sin(Math.toRadians(z));
        double[] rx = {1, 0, 0, 0, 0, a, -b, 0, 0, b, a, 0, 0, 0, 0, 1};
        double[] ry = {c, 0, d, 0, 0, 1, 0, 0, -d, 0, c, 0, 0, 0, 0, 1};
        double[] rz = {e, -f, 0, 0, f, e, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
        return multiply(multiply(rx, ry), rz);
    }

    static double[] multiply(double[] a, double[] b) {
        double[] m = new double[16];
        for (int i = 0; i < 4; i++)
            for (int j = 0; j < 4; j++)
                for (int k = 0; k < 4; k++) m[i * 4 + j] += a[i * 4 + k] * b[k * 4 + j];
        return m;
    }

    static double[] apply(double[] m, double x, double y, double z) {
        return new double[] {
            m[0] * x + m[1] * y + m[2] * z + m[3],
            m[4] * x + m[5] * y + m[6] * z + m[7],
            m[8] * x + m[9] * y + m[10] * z + m[11]
        };
    }

    static double[] cross(double[][] p) {
        double ax = p[1][0] - p[0][0], ay = p[1][1] - p[0][1], az = p[1][2] - p[0][2];
        double bx = p[3][0] - p[0][0], by = p[3][1] - p[0][1], bz = p[3][2] - p[0][2];
        return new double[] {ay * bz - az * by, az * bx - ax * bz, ax * by - ay * bx};
    }
}
