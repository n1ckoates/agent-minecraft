package com.nickoates.agentminecraft.preview;

import static java.util.Map.entry;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.awt.image.Raster;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/**
 * Turns block states into flat textured quads for the world renderer.
 *
 * <p>Geometry comes from blockstate and model JSON. The few blocks the client draws in code (chests, banners, skulls,
 * shulker boxes, pots, fluids) are rebuilt here from the same entity textures. Arithmetic stays in doubles until the
 * finished quads are stored.
 */
public final class Baker {
    private static final List<String> DIRS = List.of("down", "up", "north", "south", "west", "east");
    private static final double[][] NORMALS = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};
    private static final double[] SHADE = {0.5, 1, 0.8, 0.8, 0.6, 0.6};
    private static final Map<String, Integer> YAW = Map.of("south", 0, "west", 90, "north", 180, "east", 270);
    private static final double[] WHITE = {1, 1, 1}, CENTRE = {8, 8, 8};
    private static final double[][] WHOLE = {{0, 0}, {0, 1}, {1, 1}, {1, 0}};

    private static final int WATER = 1, LAVA = 2;
    private static final Set<String> ALWAYS_WET =
            Set.of("water", "bubble_column", "kelp", "kelp_plant", "seagrass", "tall_seagrass");
    private static final Set<String> INVISIBLE =
            Set.of("air", "cave_air", "void_air", "barrier", "light", "structure_void", "moving_piston");
    private static final Set<String> NO_MODEL = Set.of("water", "lava", "bubble_column");
    private static final Set<String> SHAPED = Set.of("snow", "farmland", "dirt_path", "lectern", "stonecutter",
            "enchanting_table", "end_portal_frame", "daylight_detector");
    private static final Set<String> CLEAR = Set.of("ice", "frosted_ice", "slime_block", "honey_block");

    private static final Map<String, Integer> DYES = Map.ofEntries(
            entry("white", 0xF9FFFE), entry("orange", 0xF9801D), entry("magenta", 0xC74EBD), entry("light_blue", 0x3AB3DA),
            entry("yellow", 0xFED83D), entry("lime", 0x80C71F), entry("pink", 0xF38BAA), entry("gray", 0x474F52),
            entry("light_gray", 0x9D9D97), entry("cyan", 0x169C9C), entry("purple", 0x8932B8), entry("blue", 0x3C44AA),
            entry("brown", 0x835432), entry("green", 0x5E7C16), entry("red", 0xB02E26), entry("black", 0x1D1D21));
    private static final Map<String, String> SKULLS = Map.of(
            "skeleton", "skeleton/skeleton", "wither_skeleton", "skeleton/wither_skeleton", "zombie", "zombie/zombie",
            "creeper", "creeper/creeper", "player", "player/wide/steve", "piglin", "piglin/piglin");
    private static final Map<String, Integer> TINTS = Map.of(
            "spruce_leaves", 0x619961, "birch_leaves", 0x80A755, "lily_pad", 0x208030, "water_cauldron", 0x3F76E4,
            "attached_melon_stem", 0xE0C71C, "attached_pumpkin_stem", 0xE0C71C, "leaf_litter", 0xA17448);
    private static final Map<String, Integer> EMISSION = Map.ofEntries(
            entry("glowstone", 15), entry("shroomlight", 15), entry("jack_o_lantern", 15), entry("fire", 15),
            entry("lava", 15), entry("lava_cauldron", 15), entry("beacon", 15), entry("conduit", 15),
            entry("end_portal", 15), entry("end_gateway", 15), entry("end_rod", 14), entry("nether_portal", 11),
            entry("crying_obsidian", 10), entry("ender_chest", 7), entry("enchanting_table", 7), entry("glow_lichen", 7),
            entry("sculk_catalyst", 6), entry("vault", 6), entry("trial_spawner", 4), entry("amethyst_cluster", 5),
            entry("large_amethyst_bud", 4), entry("medium_amethyst_bud", 2), entry("small_amethyst_bud", 1),
            entry("magma_block", 3), entry("firefly_bush", 2), entry("brewing_stand", 1), entry("brown_mushroom", 1),
            entry("dragon_egg", 1), entry("end_portal_frame", 1), entry("sculk_sensor", 1),
            entry("calibrated_sculk_sensor", 1));

    /** A quad still in doubles. p is the top left corner, eu and ev its edges, uv the four corners' coordinates. */
    private record Face(double[] p, double[] eu, double[] ev, double[] n, double[][] uv, double[] tint, double shade,
                        int tex, int cull, int glow, int ao, int fluid, int facing) {}

    private record Model(Map<String, JsonElement> textures, JsonArray elements, boolean ao) {}

    private record Look(List<List<Baked.Choice>> parts, List<Face> shape) {}

    private record TextureKey(String name, boolean translucent) {}

    private record FluidKey(int kind, int level) {}

    private final Assets assets;
    private final List<Baked.Texture> textures = new ArrayList<>();
    private final List<Boolean> solid = new ArrayList<>(); // per texture: every texel is opaque
    private final Map<TextureKey, Integer> textureIds = new HashMap<>();
    private final List<List<Baked.Quad>> models = new ArrayList<>(List.of(List.of()));
    private final Map<FluidKey, int[]> fluids = new HashMap<>();
    private final Map<String, Model> merged = new HashMap<>();
    private final Map<String, JsonObject> blockstates = new HashMap<>();
    private final Map<String, Integer> names = new HashMap<>();
    private final Set<String> missing = new TreeSet<>(), approximate = new TreeSet<>();

    private Baker(Assets assets) {
        this.assets = assets;
    }

    /** Bakes every distinct state, keyed by the text it was given as. Approximations are listed on stderr. */
    public static Baked bake(Assets assets, List<String> states) throws Exception {
        Baker baker = new Baker(assets);
        Map<String, Baked.State> out = new LinkedHashMap<>();
        for (String text : states) {
            if (out.containsKey(text)) {
                continue;
            }
            try {
                out.put(text, baker.state(text));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("cannot bake block state " + text + ": " + e.getMessage(), e);
            }
        }
        baker.missing.forEach(s -> System.err.println("preview: no exact model for " + s));
        baker.approximate.forEach(s -> System.err.println("preview: approximate: " + s));
        return new Baked(Collections.unmodifiableList(baker.textures), Collections.unmodifiableList(baker.models),
                Collections.unmodifiableMap(out));
    }

    // ---------------------------------------------------------------- assets

    /** A model with its parents' textures and elements merged in. */
    private Model model(String id) throws IOException {
        Model known = merged.get(id);
        if (known != null) {
            return known;
        }
        Map<String, JsonElement> textures = new HashMap<>();
        JsonArray elements = null;
        Boolean ao = null;
        Set<String> seen = new HashSet<>();
        String name = id;
        while (name != null && !name.isEmpty() && !bare(name).startsWith("builtin")) {
            if (!seen.add(name)) {
                missing.add("model " + id + " (its parents form a loop)");
                break;
            }
            JsonObject data = assets.json("models", name);
            if (data == null) {
                missing.add("model " + name);
                break;
            }
            if (data.has("textures")) {
                data.getAsJsonObject("textures").entrySet().forEach(e -> textures.putIfAbsent(e.getKey(), e.getValue()));
            }
            if (elements == null && data.has("elements")) {
                elements = data.getAsJsonArray("elements");
            }
            if (ao == null && data.has("ambientocclusion")) {
                ao = data.get("ambientocclusion").getAsBoolean();
            }
            name = data.has("parent") ? data.get("parent").getAsString() : null;
        }
        Model made = new Model(textures, elements, ao == null || ao);
        merged.put(id, made);
        return made;
    }

    private static String bare(String id) {
        return id.startsWith("minecraft:") ? id.substring(10) : id;
    }

    /** RGBA bytes as stored in the file. Going through getRGB would gamma-convert greyscale images. */
    private static byte[] pixels(BufferedImage image) {
        int w = image.getWidth(), h = image.getHeight();
        byte[] out = new byte[w * h * 4];
        Raster raster = image.getRaster();
        IndexColorModel palette = image.getColorModel() instanceof IndexColorModel m ? m : null;
        int bands = raster.getNumBands();
        int[] shift = new int[bands];
        for (int b = 0; b < bands; b++) {
            shift[b] = Math.max(0, raster.getSampleModel().getSampleSize(b) - 8);
        }
        int[] s = new int[bands];
        for (int y = 0, at = 0; y < h; y++) {
            for (int x = 0; x < w; x++, at += 4) {
                raster.getPixel(x, y, s);
                int r, g, b, a = 255;
                if (palette != null) {
                    r = palette.getRed(s[0]);
                    g = palette.getGreen(s[0]);
                    b = palette.getBlue(s[0]);
                    a = palette.getAlpha(s[0]);
                } else {
                    boolean grey = bands < 3;
                    r = s[0] >> shift[0];
                    g = grey ? r : s[1] >> shift[1];
                    b = grey ? r : s[2] >> shift[2];
                    if (bands == 2 || bands == 4) {
                        a = s[bands - 1] >> shift[bands - 1];
                    }
                }
                out[at] = (byte) r;
                out[at + 1] = (byte) g;
                out[at + 2] = (byte) b;
                out[at + 3] = (byte) a;
            }
        }
        return out;
    }

    private static BufferedImage decode(byte[] data) {
        if (data == null) {
            return null;
        }
        try { // ImageIO closes the stream itself
            return ImageIO.read(new MemoryCacheImageInputStream(new ByteArrayInputStream(data)));
        } catch (IOException e) {
            return null;
        }
    }

    private int texture(String name, boolean translucent) throws IOException {
        TextureKey key = new TextureKey(name, translucent);
        Integer known = textureIds.get(key);
        if (known != null) {
            return known;
        }
        byte[] data = assets.read("textures", name, ".png");
        BufferedImage image = decode(data);
        int w, h;
        byte[] px;
        if (image == null) {
            missing.add("texture " + name + (data == null ? "" : " (unreadable PNG)"));
            w = h = 2;
            byte m = (byte) 248, o = (byte) 255;
            px = new byte[] {m, 0, m, o, 0, 0, 0, o, 0, 0, 0, o, m, 0, m, o};
        } else {
            w = image.getWidth();
            h = image.getHeight();
            px = pixels(image);
            if (h > w && assets.read("textures", name, ".png.mcmeta") != null) { // first frame of an animation
                h = w;
                px = Arrays.copyOf(px, w * w * 4);
            }
        }
        boolean opaque = true, soft = false;
        for (int i = 3; i < px.length; i += 4) {
            int a = px[i] & 255;
            opaque &= a == 255;
            soft |= a > 25 && a < 230;
        }
        boolean block = name.startsWith("block/") || name.contains(":block/");
        int id = textures.size();
        textures.add(new Baked.Texture(w, h, translucent || block && soft, px));
        solid.add(opaque);
        textureIds.put(key, id);
        return id;
    }

    // ---------------------------------------------------------------- geometry

    private static double[] v(double x, double y, double z) {
        return new double[] {x, y, z};
    }

    private static double[][] rotation(char axis, double degrees) {
        double c = StrictMath.cos(Math.toRadians(degrees)), s = StrictMath.sin(Math.toRadians(degrees));
        return switch (axis) {
            case 'x' -> new double[][] {{1, 0, 0}, {0, c, -s}, {0, s, c}};
            case 'y' -> new double[][] {{c, 0, s}, {0, 1, 0}, {-s, 0, c}};
            case 'z' -> new double[][] {{c, -s, 0}, {s, c, 0}, {0, 0, 1}};
            default -> throw new IllegalArgumentException("unknown rotation axis " + axis);
        };
    }

    private static double[] apply(double[][] m, double[] v) {
        double[] out = new double[3];
        for (int i = 0; i < 3; i++) {
            out[i] = m[i][0] * v[0] + m[i][1] * v[1] + m[i][2] * v[2];
        }
        return out;
    }

    private static double[][] compose(double[][] a, double[][] b) {
        double[][] out = new double[3][3];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                out[i][j] = a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j];
            }
        }
        return out;
    }

    private static double[] about(double[][] m, double[] v, double[] o) {
        double[] r = apply(m, v(v[0] - o[0], v[1] - o[1], v[2] - o[2]));
        return v(r[0] + o[0], r[1] + o[1], r[2] + o[2]);
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static int nearest(double[] n) {
        int best = 0;
        for (int d = 1; d < 6; d++) {
            if (dot(n, NORMALS[d]) > dot(n, NORMALS[best])) {
                best = d;
            }
        }
        return best;
    }

    /** Where a point lands on a face's texture when the model gives no UVs. */
    private static double[] project(int d, double[] p) {
        double x = p[0], y = p[1], z = p[2];
        return switch (d) {
            case 0 -> new double[] {x, 16 - z};
            case 1 -> new double[] {x, z};
            case 2 -> new double[] {16 - x, 16 - y};
            case 3 -> new double[] {x, 16 - y};
            case 4 -> new double[] {z, 16 - y};
            default -> new double[] {16 - z, 16 - y};
        };
    }

    private static double[] unproject(int d, double u, double v) {
        return switch (d) {
            case 0 -> v(u, 0, 16 - v);
            case 1 -> v(u, 16, v);
            case 2 -> v(16 - u, 16 - v, 0);
            case 3 -> v(u, 16 - v, 16);
            case 4 -> v(0, 16 - v, u);
            default -> v(16, 16 - v, 16 - u);
        };
    }

    /** Top left, bottom left, bottom right, top right, as seen from outside. */
    private static double[][] corners(int d, double[] a, double[] b) {
        double x0 = a[0], y0 = a[1], z0 = a[2], x1 = b[0], y1 = b[1], z1 = b[2];
        return switch (d) {
            case 0 -> new double[][] {{x0, y0, z1}, {x0, y0, z0}, {x1, y0, z0}, {x1, y0, z1}};
            case 1 -> new double[][] {{x0, y1, z0}, {x0, y1, z1}, {x1, y1, z1}, {x1, y1, z0}};
            case 2 -> new double[][] {{x1, y1, z0}, {x1, y0, z0}, {x0, y0, z0}, {x0, y1, z0}};
            case 3 -> new double[][] {{x0, y1, z1}, {x0, y0, z1}, {x1, y0, z1}, {x1, y1, z1}};
            case 4 -> new double[][] {{x0, y1, z0}, {x0, y0, z0}, {x0, y0, z1}, {x0, y1, z1}};
            default -> new double[][] {{x1, y1, z1}, {x1, y0, z1}, {x1, y0, z0}, {x1, y1, z0}};
        };
    }

    /**
     * Adds a quad unless it has no area. Points are corner lists in 16ths and UVs in 0..1, ordered as corners().
     * ao: 1 smooth, 0 flat, -1 lit by its own block only. A null shade follows the facing.
     */
    private static void quad(List<Face> out, double[][] points, double[][] uv, int tex, double[] normal, double[] tint,
                             int cull, Double shade, int glow, int ao, int fluid) {
        double[][] p = new double[4][3];
        double[] eu = new double[3], ev = new double[3];
        for (int i = 0; i < 3; i++) {
            for (int k = 0; k < 4; k++) {
                p[k][i] = points[k][i] / 16;
            }
            eu[i] = p[3][i] - p[0][i];
            ev[i] = p[1][i] - p[0][i];
        }
        double[] n = v(ev[1] * eu[2] - ev[2] * eu[1], ev[2] * eu[0] - ev[0] * eu[2], ev[0] * eu[1] - ev[1] * eu[0]);
        double size = Math.sqrt(dot(n, n));
        if (size < 1e-9) {
            return;
        }
        n = v(n[0] / size, n[1] / size, n[2] / size);
        if (dot(n, normal) < 0) {
            n = v(-n[0], -n[1], -n[2]);
        }
        int facing = nearest(n);
        out.add(new Face(p[0], eu, ev, n, uv, tint, shade == null ? SHADE[facing] : shade, tex, cull, glow, ao, fluid, facing));
    }

    private int add(List<Face> faces) {
        List<Baked.Quad> quads = new ArrayList<>(faces.size());
        for (Face f : faces) {
            double[] o = f.uv[0], u = f.uv[3], v = f.uv[1];
            quads.add(new Baked.Quad(vec(f.p), vec(f.eu), vec(f.ev), vec(f.n), (float) o[0], (float) o[1],
                    (float) (u[0] - o[0]), (float) (u[1] - o[1]), (float) (v[0] - o[0]), (float) (v[1] - o[1]),
                    vec(f.tint), (float) f.shade, f.tex, f.cull, f.glow, f.ao, f.fluid, f.facing));
        }
        models.add(Collections.unmodifiableList(quads));
        return models.size() - 1;
    }

    private static Baked.V vec(double[] v) {
        return new Baked.V((float) v[0], (float) v[1], (float) v[2]);
    }

    // ---------------------------------------------------------------- JSON models

    private static double number(JsonObject o, String key) {
        return o.has(key) ? o.get(key).getAsDouble() : 0;
    }

    private static double[] numbers(JsonElement e) {
        JsonArray a = e.getAsJsonArray();
        double[] out = new double[a.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = a.get(i).getAsDouble();
        }
        return out;
    }

    private static boolean flag(JsonObject o, String key, boolean fallback) {
        return o.has(key) ? o.get(key).getAsBoolean() : fallback;
    }

    private static String sprite(JsonElement e) {
        return e.isJsonObject() ? e.getAsJsonObject().get("sprite").getAsString() : e.getAsString();
    }

    /** The quads of one blockstate model reference, or null when the model has no elements. */
    private List<Face> jsonModel(JsonObject ref, IntFunction<double[]> tints) throws IOException {
        Model model = model(ref.get("model").getAsString());
        if (model.elements == null) {
            return null;
        }
        // 0 - x rather than -x, so an absent turn does not become a negative zero.
        double[][] turn = compose(rotation('y', 0 - number(ref, "y")),
                compose(rotation('x', 0 - number(ref, "x")), rotation('z', 0 - number(ref, "z"))));
        boolean uvlock = flag(ref, "uvlock", false);
        List<Face> out = new ArrayList<>();
        for (JsonElement item : model.elements) {
            JsonObject el = item.getAsJsonObject();
            if (!el.has("faces")) {
                continue;
            }
            double[] a = numbers(el.get("from")), b = numbers(el.get("to"));
            double[][] local = null;
            double[] origin = CENTRE, scale = {1, 1, 1};
            if (el.has("rotation")) {
                JsonObject spin = el.getAsJsonObject("rotation");
                if (spin.has("origin")) {
                    origin = numbers(spin.get("origin"));
                }
                local = spin.has("axis") ? rotation(spin.get("axis").getAsString().charAt(0), number(spin, "angle"))
                        : compose(rotation('z', number(spin, "z")),
                                compose(rotation('y', number(spin, "y")), rotation('x', number(spin, "x"))));
                if (flag(spin, "rescale", false)) {
                    for (int i = 0; i < 3; i++) {
                        scale[i] = 1 / Math.max(Math.abs(local[0][i]), Math.max(Math.abs(local[1][i]), Math.abs(local[2][i])));
                    }
                }
            }
            Double shade = flag(el, "shade", true) ? null : 1.0;
            if (el.has("shade_direction_override")) {
                int override = DIRS.indexOf(el.get("shade_direction_override").getAsString());
                shade = override >= 0 ? (Double) SHADE[override] : shade;
            }
            int glow = (int) number(el, "light_emission");
            for (Map.Entry<String, JsonElement> side : el.getAsJsonObject("faces").entrySet()) {
                int d = direction(side.getKey());
                JsonObject face = side.getValue().getAsJsonObject();
                double[][] pts = corners(d, a, b);
                double[][] uv = faceUv(face, d, pts);
                if (uvlock) {
                    int turned = nearest(apply(turn, NORMALS[d]));
                    double[] o = project(turned, about(turn, unproject(d, 0, 0), CENTRE));
                    double[] e = project(turned, about(turn, unproject(d, 1, 0), CENTRE));
                    double[] f = project(turned, about(turn, unproject(d, 0, 1), CENTRE));
                    for (int i = 0; i < 4; i++) {
                        double u = uv[i][0], w = uv[i][1];
                        uv[i] = new double[] {o[0] + u * (e[0] - o[0]) + w * (f[0] - o[0]),
                                o[1] + u * (e[1] - o[1]) + w * (f[1] - o[1])};
                    }
                }
                double[] normal = NORMALS[d];
                if (local != null) {
                    for (int i = 0; i < 4; i++) {
                        double[] q = pts[i];
                        pts[i] = about(local, v((q[0] - origin[0]) * scale[0] + origin[0],
                                (q[1] - origin[1]) * scale[1] + origin[1], (q[2] - origin[2]) * scale[2] + origin[2]), origin);
                    }
                    normal = apply(local, normal);
                }
                for (int i = 0; i < 4; i++) {
                    pts[i] = about(turn, pts[i], CENTRE);
                    uv[i] = new double[] {uv[i][0] / 16, uv[i][1] / 16};
                }
                int cull = face.has("cullface")
                        ? nearest(apply(turn, NORMALS[direction(face.get("cullface").getAsString())])) : -1;
                int index = face.has("tintindex") ? face.get("tintindex").getAsInt() : -1;
                quad(out, pts, uv, faceTexture(face.get("texture"), model.textures), apply(turn, normal),
                        index >= 0 ? tints.apply(index) : WHITE, cull, shade, glow, model.ao ? 1 : 0, 0);
            }
        }
        return out;
    }

    private static int direction(String name) {
        int d = DIRS.indexOf(name);
        if (d < 0) {
            throw new IllegalArgumentException("unknown model direction " + name);
        }
        return d;
    }

    private static double[][] faceUv(JsonObject face, int d, double[][] pts) {
        double[] r;
        if (face.has("uv")) {
            r = numbers(face.get("uv"));
        } else {
            double[] from = project(d, pts[0]), to = project(d, pts[2]);
            r = new double[] {from[0], from[1], to[0], to[1]};
        }
        double[][] uv = {{r[0], r[1]}, {r[0], r[3]}, {r[2], r[3]}, {r[2], r[1]}};
        int step = Math.floorDiv((int) number(face, "rotation"), 90);
        double[][] out = new double[4][];
        for (int i = 0; i < 4; i++) {
            out[i] = uv[Math.floorMod(i + step, 4)];
        }
        return out;
    }

    private int faceTexture(JsonElement ref, Map<String, JsonElement> textures) throws IOException {
        boolean translucent = false;
        String tex = "missing";
        for (int i = 0; i < 16 && ref != null; i++) {
            if (ref.isJsonObject()) {
                translucent = flag(ref.getAsJsonObject(), "force_translucent", false);
            }
            tex = sprite(ref);
            if (!tex.startsWith("#") && !textures.containsKey(tex)) { // heavy_core leaves its "#" out
                break;
            }
            ref = textures.get(tex.replaceFirst("^#+", ""));
            tex = "missing";
        }
        return texture(tex, translucent);
    }

    // ---------------------------------------------------------------- blocks drawn in code

    private static final int[][] BOX = {{5, 4, 0, 1}, {2, 3, 7, 6}, {0, 4, 7, 3}, {1, 0, 3, 2}, {5, 1, 2, 6}, {4, 5, 6, 7}};
    private static final int[] BOX_NORMALS = {0, 1, 4, 2, 5, 3};

    /** One box of a code-drawn model, unfolded on its texture the way the client's ModelPart does it. */
    private void cuboid(List<Face> out, String tex, int tw, int th, double u, double v, double[] low, double[] dims,
                        UnaryOperator<double[]> place, double[] tint, double grow) throws IOException {
        double w = dims[0], h = dims[1], d = dims[2];
        double x0 = low[0] - grow, y0 = low[1] - grow, z0 = low[2] - grow;
        double x1 = low[0] + w + grow, y1 = low[1] + h + grow, z1 = low[2] + d + grow;
        double[][] c = {{x0, y0, z0}, {x1, y0, z0}, {x1, y1, z0}, {x0, y1, z0}, {x0, y0, z1}, {x1, y0, z1}, {x1, y1, z1}, {x0, y1, z1}};
        double[][] spans = { // left, top, right, bottom on the texture
            {u + d, v, u + d + w, v + d}, {u + d + w, v + d, u + d + w + w, v}, {u, v + d, u + d, v + d + h},
            {u + d, v + d, u + d + w, v + d + h}, {u + d + w, v + d, u + d + w + d, v + d + h},
            {u + d + w + d, v + d, u + d + w + d + w, v + d + h}};
        double[] zero = place.apply(v(0, 0, 0));
        for (int i = 0; i < 6; i++) {
            int[] k = BOX[i]; // top right, top left, bottom left, bottom right
            double[][] pts = {place.apply(c[k[1]]), place.apply(c[k[2]]), place.apply(c[k[3]]), place.apply(c[k[0]])};
            double l = spans[i][0] / tw, t = spans[i][1] / th, r = spans[i][2] / tw, b = spans[i][3] / th;
            double[] n = place.apply(NORMALS[BOX_NORMALS[i]]);
            quad(out, pts, new double[][] {{l, t}, {l, b}, {r, b}, {r, t}}, texture(tex, false),
                    v(n[0] - zero[0], n[1] - zero[1], n[2] - zero[2]), tint, -1, null, 0, -1, 0);
        }
    }

    private static double rotationDegrees(Map<String, String> props) {
        return integer(props, "rotation", 0) * 22.5;
    }

    private List<Face> drawnInCode(String name, Map<String, String> props) throws IOException {
        if (name.contains(":")) {
            return null; // another namespace's chest need not look like the vanilla one
        }
        if (name.endsWith("chest")) {
            return chest(name, props);
        }
        if (name.endsWith("banner")) {
            return banner(name, props);
        }
        if (name.endsWith("_skull") || name.endsWith("_head")) {
            return skull(name, props);
        }
        if (name.endsWith("shulker_box")) {
            String colour = name.equals("shulker_box") ? "" : "_" + name.replace("_shulker_box", "");
            if (!props.getOrDefault("facing", "up").equals("up")) {
                approximate.add("sideways and upside-down shulker boxes are drawn upright");
            }
            UnaryOperator<double[]> place = p -> v(p[0] + 8, 24 - p[1], 8 - p[2]);
            String tex = "entity/shulker/shulker" + colour;
            List<Face> out = new ArrayList<>();
            cuboid(out, tex, 64, 64, 0, 0, v(-8, 8, -8), v(16, 12, 16), place, WHITE, 0);
            cuboid(out, tex, 64, 64, 0, 28, v(-8, 16, -8), v(16, 8, 16), place, WHITE, 0);
            return out;
        }
        return name.equals("decorated_pot") ? pot() : null;
    }

    private static int facing(Map<String, String> props) {
        return YAW.getOrDefault(props.getOrDefault("facing", ""), 0);
    }

    private List<Face> chest(String name, Map<String, String> props) throws IOException {
        String kind = name.replace("waxed_", "").replace("_chest", "");
        if (kind.endsWith("copper")) {
            kind = kind.equals("copper") ? "copper" : "copper_" + kind.replace("_copper", "");
        }
        String half = props.getOrDefault("type", "single");
        int x = 1, w = 14, lx = 7, lw = 2;
        if (half.equals("left")) {
            x = 0;
            w = 15;
            lx = 0;
            lw = 1;
        } else if (half.equals("right")) {
            w = 15;
            lx = 15;
            lw = 1;
        }
        String tex = "entity/chest/" + (kind.equals("chest") ? "normal" : kind) + (half.equals("single") ? "" : "_" + half);
        double[][] turn = rotation('y', 0 - facing(props));
        UnaryOperator<double[]> place = p -> about(turn, p, CENTRE);
        List<Face> out = new ArrayList<>();
        cuboid(out, tex, 64, 64, 0, 19, v(x, 0, 1), v(w, 10, 14), place, WHITE, 0);
        cuboid(out, tex, 64, 64, 0, 0, v(x, 9, 1), v(w, 5, 14), place, WHITE, 0);
        cuboid(out, tex, 64, 64, 0, 0, v(lx, 7, 15), v(lw, 4, 1), place, WHITE, 0);
        return out;
    }

    private List<Face> banner(String name, Map<String, String> props) throws IOException {
        boolean wall = name.endsWith("wall_banner");
        Integer dye = DYES.get(name.replace("_wall_banner", "").replace("_banner", ""));
        if (dye == null) {
            return null;
        }
        approximate.add("banners show their base colour only: block states carry no patterns");
        double[] tint = rgb(dye);
        double[][] turn = rotation('y', 0 - (wall ? facing(props) : rotationDegrees(props)));
        double s = 2 / 3.0;
        UnaryOperator<double[]> place = p -> {
            double[] q = apply(turn, v(p[0] * s, -p[1] * s, -p[2] * s));
            return v(q[0] + 8, q[1], q[2] + 8);
        };
        String wood = "entity/banner/banner_base", cloth = "entity/banner/base";
        List<Face> out = new ArrayList<>();
        if (wall) {
            cuboid(out, wood, 64, 64, 0, 42, v(-10, -20.5, 9.5), v(20, 2, 2), place, WHITE, 0);
            cuboid(out, cloth, 64, 64, 0, 0, v(-10, -20.5, 8.5), v(20, 40, 1), place, tint, 0);
        } else {
            cuboid(out, wood, 64, 64, 44, 0, v(-1, -42, -1), v(2, 42, 2), place, WHITE, 0);
            cuboid(out, wood, 64, 64, 0, 42, v(-10, -44, -1), v(20, 2, 2), place, WHITE, 0);
            cuboid(out, cloth, 64, 64, 0, 0, v(-10, -44, -2), v(20, 40, 1), place, tint, 0);
        }
        return out;
    }

    private List<Face> skull(String name, Map<String, String> props) throws IOException {
        String kind = name.replace("_wall", "").replace("_skull", "").replace("_head", "");
        if (!SKULLS.containsKey(kind)) {
            return null;
        }
        if (kind.equals("player")) {
            approximate.add("player heads use the default skin: block states carry no profile");
        }
        boolean wall = name.contains("_wall_");
        int facing = facing(props);
        double[][] turn = rotation('y', 0 - (wall ? facing + 180 : rotationDegrees(props)));
        int stepX = facing == 90 ? -1 : facing == 270 ? 1 : 0, stepZ = facing == 0 ? 1 : facing == 180 ? -1 : 0;
        double[] at = wall ? v(8 - stepX * 4, 4, 8 - stepZ * 4) : v(8, 0, 8);
        UnaryOperator<double[]> place = p -> {
            double[] q = apply(turn, v(-p[0], -p[1], p[2]));
            return v(q[0] + at[0], q[1] + at[1], q[2] + at[2]);
        };
        String tex = "entity/" + SKULLS.get(kind);
        int th = kind.contains("skeleton") || kind.equals("creeper") ? 32 : 64;
        boolean piglin = kind.equals("piglin");
        double[] low = v(piglin ? -5 : -4, -8, -4), dims = v(piglin ? 10 : 8, 8, 8);
        List<Face> out = new ArrayList<>();
        cuboid(out, tex, 64, th, 0, 0, low, dims, place, WHITE, 0);
        if (kind.equals("player") || kind.equals("zombie")) {
            cuboid(out, tex, 64, th, 32, 0, low, dims, place, WHITE, 0.25);
        }
        return out;
    }

    private List<Face> pot() throws IOException {
        approximate.add("decorated pots are drawn plain: block states carry no sherds");
        String base = "entity/decorated_pot/decorated_pot_base", side = "entity/decorated_pot/decorated_pot_side";
        double[] a = v(1, 0, 1), b = v(15, 16, 15);
        List<Face> out = new ArrayList<>();
        double l = 1 / 16.0, r = 15 / 16.0;
        for (int d = 2; d < 6; d++) {
            quad(out, corners(d, a, b), new double[][] {{l, 0}, {l, 1}, {r, 1}, {r, 0}}, texture(side, false), NORMALS[d],
                    WHITE, -1, null, 0, -1, 0);
        }
        double[][] top = {{0, 13 / 32.0}, {0, 27 / 32.0}, {14 / 32.0, 27 / 32.0}, {14 / 32.0, 13 / 32.0}};
        for (int d = 0; d < 2; d++) {
            quad(out, corners(d, a, b), top, texture(base, false), NORMALS[d], WHITE, -1, null, 0, -1, 0);
        }
        cuboid(out, base, 32, 32, 0, 0, v(4, 17, 4), v(8, 3, 8), p -> p, WHITE, 0);
        cuboid(out, base, 32, 32, 0, 5, v(5, 16, 5), v(6, 1, 6), p -> p, WHITE, 0);
        return out;
    }

    /** Two models: an open surface, and the full column used when the same fluid is above. */
    private int[] fluid(int kind, int level) throws IOException {
        FluidKey key = new FluidKey(kind, level);
        int[] known = fluids.get(key);
        if (known != null) {
            return known;
        }
        String name = kind == WATER ? "water" : "lava";
        double[] tint = kind == WATER ? rgb(0x3F76E4) : WHITE;
        double[] heights = {level >= 8 ? 16 : 16.0 * (8 - level) / 9, 16};
        int[] made = new int[2];
        for (int i = 0; i < 2; i++) {
            List<Face> out = new ArrayList<>();
            int still = texture("block/" + name + "_still", false), flow = texture("block/" + name + "_flow", false);
            double v = heights[i] / 32;
            for (int d = 0; d < 6; d++) {
                double[][] pts = corners(d, v(0, 0, 0), v(16, heights[i], 16));
                double[][] uv = d < 2 ? WHOLE : new double[][] {{0, 0}, {0, v}, {.5, v}, {.5, 0}};
                quad(out, pts, uv, d < 2 ? still : flow, NORMALS[d], tint, d, null, 0, 1, kind);
                if (d == 1) { // the surface is visible from below too
                    quad(out, pts, uv, still, NORMALS[0], tint, d, null, 0, 1, kind);
                }
            }
            made[i] = add(out);
        }
        fluids.put(key, made);
        return made;
    }

    // ---------------------------------------------------------------- block states

    private static final java.util.Properties DEFAULTS = loadDefaults();

    private static java.util.Properties loadDefaults() {
        var properties = new java.util.Properties();
        try (var in = Baker.class.getResourceAsStream("/defaults.properties")) {
            if (in == null) throw new IOException("Missing defaults.properties. Run ./gradlew installDist");
            properties.load(in);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return properties;
    }

    private Baked.State state(String text) throws IOException {
        int bracket = text.indexOf('[');
        String name = bare(bracket < 0 ? text : text.substring(0, bracket));
        Map<String, String> props = pairs(DEFAULTS.getProperty(name, ""));
        if (bracket >= 0) {
            if (!text.endsWith("]")) throw new IllegalArgumentException("Missing ]");
            props.putAll(pairs(text.substring(bracket + 1, text.length() - 1)));
        }
        Look look = new Look(List.of(), List.of());
        if (!INVISIBLE.contains(name) && !NO_MODEL.contains(name)) {
            List<Face> own = drawnInCode(name, props);
            look = own != null ? new Look(List.of(List.of(new Baked.Choice(1, add(own)))), own) : fromBlockstate(text, name, props);
        }
        int kind = name.equals("lava") ? LAVA
                : ALWAYS_WET.contains(name) || "true".equals(props.get("waterlogged")) ? WATER : 0;
        boolean pure = name.equals("water") || name.equals("lava");
        int[] fluid = kind == 0 ? new int[] {-1, -1} : fluid(kind, pure ? integer(props, "level", 0) : 0);
        boolean leaves = name.endsWith("leaves");
        int cover = name.endsWith("shulker_box") || leaves ? 0 : coverage(look.shape);
        boolean opaque = cover == 63;
        boolean shaped = name.endsWith("_slab") || name.endsWith("_stairs") || SHAPED.contains(name);
        boolean dims = kind == WATER || leaves || name.equals("cobweb") || CLEAR.contains(name);
        boolean same = name.contains("glass") || CLEAR.contains(name) || name.endsWith("_grate") || name.endsWith("bars");
        int id = names.computeIfAbsent(name, k -> names.size());
        return new Baked.State(id, opaque ? 1 : 0, opaque || shaped ? cover : 0, dims ? 1 : 0, same ? 1 : 0,
                emission(name, props), kind, fluid[0], fluid[1], look.parts);
    }

    private static Map<String, String> pairs(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String pair : text.split(",")) {
            if (pair.isEmpty()) {
                continue;
            }
            int at = pair.indexOf('=');
            if (at < 0) {
                throw new IllegalArgumentException("expected property=value, not " + pair);
            }
            out.put(pair.substring(0, at), pair.substring(at + 1));
        }
        return out;
    }

    private static int integer(Map<String, String> props, String key, int fallback) {
        String value = props.get(key);
        return value == null ? fallback : Integer.parseInt(value);
    }

    private Look fromBlockstate(String text, String name, Map<String, String> props) throws IOException {
        if (!blockstates.containsKey(name)) {
            blockstates.put(name, assets.json("blockstates", name));
        }
        JsonObject data = blockstates.get(name);
        if (data == null) {
            missing.add(text);
            return placeholder(null);
        }
        List<JsonElement> chosen = new ArrayList<>();
        if (data.has("variants")) {
            JsonElement first = null, match = null;
            for (Map.Entry<String, JsonElement> e : data.getAsJsonObject("variants").entrySet()) {
                first = first == null ? e.getValue() : first;
                if (pairs(e.getKey()).entrySet().stream().allMatch(p -> p.getValue().equals(props.get(p.getKey())))) {
                    match = e.getValue();
                    break;
                }
            }
            if (match == null) { // an export without state properties still gets the first listed look
                missing.add(text + " (no matching variant)");
                match = first;
            }
            if (match != null) {
                chosen.add(match);
            }
        }
        if (data.has("multipart")) {
            for (JsonElement part : data.getAsJsonArray("multipart")) {
                if (matches(part.getAsJsonObject().get("when"), props)) {
                    chosen.add(part.getAsJsonObject().get("apply"));
                }
            }
        }
        List<List<Baked.Choice>> parts = new ArrayList<>();
        List<Face> fixed = new ArrayList<>(), shape = new ArrayList<>();
        for (JsonElement choice : chosen) {
            List<JsonElement> refs = choice.isJsonArray() ? choice.getAsJsonArray().asList() : List.of(choice);
            List<List<Face>> baked = new ArrayList<>();
            for (JsonElement ref : refs) {
                baked.add(jsonModel(ref.getAsJsonObject(), index -> tint(name, props, index)));
            }
            if (baked.contains(null)) {
                if (name.equals("pitcher_crop")) { // nothing grows in the upper half yet
                    continue;
                }
                missing.add(text + " (drawn in code)");
                JsonElement particle = model(refs.get(0).getAsJsonObject().get("model").getAsString()).textures.get("particle");
                return placeholder(particle == null ? null : sprite(particle));
            }
            shape.addAll(baked.get(0));
            if (refs.size() == 1) {
                fixed.addAll(baked.get(0));
                continue;
            }
            List<Baked.Choice> part = new ArrayList<>();
            for (int i = 0; i < refs.size(); i++) {
                JsonObject ref = refs.get(i).getAsJsonObject();
                part.add(new Baked.Choice(ref.has("weight") ? ref.get("weight").getAsInt() : 1, add(baked.get(i))));
            }
            parts.add(List.copyOf(part));
        }
        if (!fixed.isEmpty()) {
            parts.add(List.of(new Baked.Choice(1, add(fixed))));
        }
        return new Look(List.copyOf(parts), shape);
    }

    private Look placeholder(String sprite) throws IOException {
        int tex = texture(sprite == null || sprite.isEmpty() || sprite.startsWith("#") ? "missing" : sprite, false);
        List<Face> out = new ArrayList<>();
        for (int d = 0; d < 6; d++) {
            quad(out, corners(d, v(3, 0, 3), v(13, 12, 13)), WHOLE, tex, NORMALS[d], WHITE, -1, null, 0, 0, 0);
        }
        return new Look(List.of(List.of(new Baked.Choice(1, add(out)))), out);
    }

    /** Bit per direction whose whole cell side is covered by opaque texels. */
    private int coverage(List<Face> faces) {
        int mask = 0;
        for (int d = 0; d < 6; d++) {
            int axis = d < 2 ? 1 : d < 4 ? 2 : 0, level = d & 1;
            int i = axis == 0 ? 1 : 0, j = axis == 2 ? 1 : 2, count = 0;
            boolean[] seen = new boolean[256];
            for (Face f : faces) {
                if (f.facing != d || !solid.get(f.tex)) {
                    continue;
                }
                double[] far = new double[3];
                for (int k = 0; k < 3; k++) {
                    far[k] = f.p[k] + f.eu[k] + f.ev[k];
                }
                if (Math.abs(f.p[axis] - level) > 1e-4 || Math.abs(far[axis] - level) > 1e-4) {
                    continue;
                }
                int a0 = (int) Math.rint(f.p[i] * 16), a1 = (int) Math.rint(far[i] * 16);
                int b0 = (int) Math.rint(f.p[j] * 16), b1 = (int) Math.rint(far[j] * 16);
                for (int a = Math.max(Math.min(a0, a1), 0); a < Math.min(Math.max(a0, a1), 16); a++) {
                    for (int b = Math.max(Math.min(b0, b1), 0); b < Math.min(Math.max(b0, b1), 16); b++) {
                        count += seen[a * 16 + b] ? 0 : 1;
                        seen[a * 16 + b] = true;
                    }
                }
            }
            mask |= count == 256 ? 1 << d : 0;
        }
        return mask;
    }

    private static boolean matches(JsonElement when, Map<String, String> props) {
        if (when == null || when.isJsonNull() || when.getAsJsonObject().isEmpty()) {
            return true;
        }
        JsonObject rule = when.getAsJsonObject();
        if (rule.has("OR")) {
            return rule.getAsJsonArray("OR").asList().stream().anyMatch(w -> matches(w, props));
        }
        if (rule.has("AND")) {
            return rule.getAsJsonArray("AND").asList().stream().allMatch(w -> matches(w, props));
        }
        return rule.entrySet().stream().allMatch(e -> {
            String value = props.get(e.getKey()), wanted = e.getValue().getAsString();
            boolean not = wanted.startsWith("!");
            return value != null && not != List.of((not ? wanted.substring(1) : wanted).split("\\|")).contains(value);
        });
    }

    private static double[] rgb(int value) {
        return v((value >> 16 & 255) / 255.0, (value >> 8 & 255) / 255.0, (value & 255) / 255.0);
    }

    /** Plains colours: block states carry no biome. */
    private double[] tint(String name, Map<String, String> props, int index) {
        if (name.equals("redstone_wire")) {
            double f = integer(props, "power", 0) / 15.0;
            return v(f * 0.6 + (f != 0 ? 0.4 : 0.3), Math.max(0, f * f * 0.7 - 0.5), Math.max(0, f * f * 0.6 - 0.7));
        }
        if (name.equals("melon_stem") || name.equals("pumpkin_stem")) {
            int age = integer(props, "age", 7);
            return v(age * 32 / 255.0, (255 - age * 8) / 255.0, age * 4 / 255.0);
        }
        Integer fixed = TINTS.get(name);
        if (fixed != null) {
            return rgb(fixed);
        }
        if (index == 0 && (name.equals("pink_petals") || name.equals("wildflowers"))) {
            return WHITE;
        }
        approximate.add("grass and foliage use plains colours: block states carry no biome");
        return rgb(name.endsWith("leaves") || name.equals("vine") ? 0x77AB2F : 0x91BD59);
    }

    private static int emission(String name, Map<String, String> props) {
        boolean lit = "true".equals(props.get("lit"));
        if (name.equals("light")) {
            return integer(props, "level", 15);
        }
        if (name.endsWith("candle") || name.endsWith("candle_cake")) {
            return lit ? 3 * integer(props, "candles", 1) : 0;
        }
        if (name.endsWith("copper_bulb")) {
            int worn = name.contains("exposed") ? 12 : name.contains("weathered") ? 8 : name.contains("oxidized") ? 4 : 15;
            return lit ? worn : 0;
        }
        if (name.startsWith("soul_") && (name.endsWith("torch") || name.endsWith("lantern") || name.endsWith("fire"))) {
            return name.endsWith("campfire") && !lit ? 0 : 10;
        }
        if (name.contains("redstone") && name.endsWith("torch")) {
            return "false".equals(props.get("lit")) ? 0 : 7;
        }
        if (name.endsWith("torch")) {
            return 14;
        }
        if (name.endsWith("campfire")) {
            return lit ? 15 : 0;
        }
        if (name.equals("redstone_lamp")) {
            return lit ? 15 : 0;
        }
        if (name.equals("furnace") || name.equals("smoker") || name.equals("blast_furnace")) {
            return lit ? 13 : 0;
        }
        if (name.endsWith("redstone_ore")) {
            return lit ? 9 : 0;
        }
        if (name.startsWith("cave_vines")) {
            return "true".equals(props.get("berries")) ? 14 : 0;
        }
        if (name.equals("sea_pickle")) {
            return "true".equals(props.get("waterlogged")) ? 3 + 3 * integer(props, "pickles", 1) : 0;
        }
        if (name.equals("respawn_anchor")) {
            return new int[] {0, 3, 7, 11, 15}[Math.clamp(integer(props, "charges", 0), 0, 4)];
        }
        if (name.endsWith("froglight") || name.endsWith("lantern")) {
            return 15;
        }
        return EMISSION.getOrDefault(name, 0);
    }
}
