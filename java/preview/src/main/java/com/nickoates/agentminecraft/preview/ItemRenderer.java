package com.nickoates.agentminecraft.preview;

import static com.nickoates.agentminecraft.preview.ItemModels.*;

import java.awt.image.BufferedImage;
import java.util.*;

/**
 * Draws item models offline with a small software rasteriser: no game client, window or GPU.
 *
 * <p>Geometry, display transforms, lighting equation and hand, head and slot poses follow the 26.4
 * client. Inventory and first-person views reproduce the game's framing; the rest are framed to show
 * the item off.
 */
public final class ItemRenderer {
    /** Pass as yaw or pitch to get the recommended angle for the view and model. */
    public static final double AUTO = Double.NaN;

    public static final List<String> VIEWS = List.of("turntable", "firstperson", "thirdperson", "gui", "head");

    private static final int MAX_SIZE = 4096;
    private static final double[][] STUDIO = {unit(-.5, .9, .9), unit(.8, .3, .6)};
    private static final double[][] WORLD = {unit(.2, 1, -.7), unit(-.2, 1, .7)};
    private static final double[][] SLOT_FLAT, SLOT_3D;

    static {
        // Lighting.ITEMS_FLAT and ITEMS_3D. The client's slot space is y-down; this one is y-up.
        double[] flat = multiply(rotate(0, -22.5, 0), rotate(135, 0, 0));
        double[] turn = multiply(rotate(0, Math.toDegrees(1.0821041), 0), rotate(Math.toDegrees(3.2375858), 0, 0));
        double[] side = multiply(turn, flat);
        SLOT_FLAT = new double[2][];
        SLOT_3D = new double[2][];
        for (int i = 0; i < 2; i++) {
            double[] l = WORLD[i];
            double[] f = apply(flat, l[0], l[1], l[2]);
            SLOT_FLAT[i] = new double[] {f[0], -f[1], f[2]};
            SLOT_3D[i] = apply(side, l[0], l[1], l[2]);
        }
    }

    private record Posed(Quad quad, double[] pose, double[][] lights, boolean glows) {}

    private ItemRenderer() {}

    /**
     * Renders one item.
     *
     * @param id an item ID, or a model ID such as {@code minecraft:block/stone} when rawModel is set
     * @param view one of {@link #VIEWS}
     * @param yaw degrees, positive turning the subject anticlockwise seen from above; zero shows a
     *     model's south face, or the player's front. Ignored by gui and firstperson. See {@link #AUTO}
     * @param pitch degrees the camera looks down from. Ignored by gui and firstperson
     * @param cooldown remaining cooldown, 1 just after use and 0 when ready
     * @param flag custom_model_data flag 0
     * @throws UnsupportedOperationException for models only the client can draw
     */
    public static BufferedImage render(
            Assets assets, String id, boolean rawModel, String view, int width, int height, double yaw,
            double pitch, double cooldown, boolean flag)
            throws Exception {
        if (!VIEWS.contains(view)) throw new IllegalArgumentException("Unknown view '" + view + "'; use one of " + VIEWS);
        if (width < 16 || height < 16 || width > MAX_SIZE || height > MAX_SIZE)
            throw new IllegalArgumentException("Size must be 16 to " + MAX_SIZE + " pixels, not " + width + "x" + height);
        if (Double.isInfinite(yaw) || Double.isInfinite(pitch)) throw new IllegalArgumentException("Angles must be finite");
        if (!(cooldown >= 0 && cooldown <= 1))
            throw new IllegalArgumentException("Cooldown must be 0 to 1, not " + cooldown);
        id = Assets.id(id);
        ItemModels models = new ItemModels(assets);
        List<Layer> layers = layers(models, id, rawModel, view, cooldown, flag);
        if (layers.stream().allMatch(l -> l.quads().isEmpty()))
            throw new UnsupportedOperationException(
                    "'" + id + "' has nothing to draw in " + view + ": its model has no elements or sprite layers");

        long pixels = (long) width * height;
        Canvas canvas = new Canvas(width, height, pixels <= 1 << 20 ? 4 : pixels <= 1 << 22 ? 2 : 1);
        switch (view) {
            case "gui" -> gui(canvas, layers, !rawModel && models.oversized(id));
            case "firstperson" -> firstPerson(canvas, layers);
            case "turntable" -> turntable(canvas, layers, yaw, pitch);
            default -> mannequin(canvas, models, layers, view.equals("head"), yaw, pitch);
        }
        return canvas.image();
    }

    static List<Layer> layers(ItemModels models, String id, boolean raw, String view, double cooldown, boolean flag)
            throws Exception {
        return raw ? List.of(models.raw(id)) : models.item(id, new Context(context(view), cooldown, flag));
    }

    private static String context(String view) {
        return switch (view) {
            case "firstperson" -> "firstperson_righthand";
            case "thirdperson" -> "thirdperson_righthand";
            case "turntable" -> "none";
            default -> view;
        };
    }

    private static void turntable(Canvas canvas, List<Layer> layers, double yaw, double pitch) {
        boolean flat = layers.stream().noneMatch(Layer::sideLit);
        if (Double.isNaN(yaw)) yaw = flat ? 25 : front(layers);
        if (Double.isNaN(pitch)) pitch = flat ? 12 : 22;
        List<Posed> scene = new ArrayList<>();
        add(scene, layers, identity(), "none", STUDIO, true);
        double[][] b = bounds(scene);
        double[] centre =
                translate(-(b[0][0] + b[1][0]) / 2, -(b[0][1] + b[1][1]) / 2, -(b[0][2] + b[1][2]) / 2);
        frame(canvas, scene, scene, centre, yaw, pitch, .88);
    }

    /** Blocks face north but chests and heads face south; a model's own slot angle says which. */
    private static double front(List<Layer> layers) {
        var gui = layers.getFirst().display().getAsJsonObject("gui");
        double turn = gui != null && gui.has("rotation") ? gui.getAsJsonArray("rotation").get(1).getAsDouble() : 0;
        return turn == 0 ? 215 : turn - 10;
    }

    private static void firstPerson(Canvas canvas, List<Layer> layers) {
        List<Posed> scene = new ArrayList<>();
        add(scene, layers, translate(.56, -.52, -.72), "firstperson_righthand", WORLD, true);
        canvas.backdrop();
        canvas.perspective(70);
        canvas.draw(scene, identity());
    }

    private static void gui(Canvas canvas, List<Layer> layers, boolean oversized) {
        // Whole slot pixels keep sprites as crisp as they are at an integer GUI scale.
        double size = Math.min(canvas.width, canvas.height);
        double pixel = size < 24 ? size / 16 : Math.max(1, Math.floor(size * .9 / 18));
        canvas.backdrop();
        canvas.slot(pixel);
        List<Posed> scene = new ArrayList<>();
        for (Layer l : layers) add(scene, List.of(l), identity(), "gui", l.sideLit() ? SLOT_3D : SLOT_FLAT, false);
        canvas.orthographic(pixel * 16, 0, 0);
        if (!oversized) canvas.clip(pixel * 8);
        canvas.draw(scene, identity());
    }

    private static void mannequin(
            Canvas canvas, ItemModels models, List<Layer> layers, boolean worn, double yaw, double pitch)
            throws Exception {
        if (Double.isNaN(yaw)) yaw = worn ? -28 : 40;
        if (Double.isNaN(pitch)) pitch = 10;
        // Player models are y-down and face -z; turn the player to face the camera at yaw 0.
        double[] body = scale(1, -1, -1);
        double[] arm = multiply(multiply(body, translate(-5 / 16.0, 2 / 16.0, 0)), rotate(worn ? 0 : -18, 0, 0));
        Texture skin = models.texture("minecraft:entity/player/wide/steve");
        List<Posed> focus = new ArrayList<>(), scene = new ArrayList<>();
        part(focus, skin, body, 0, 0, -4, -8, -4, 8, 8, 8, 0);
        part(focus, skin, body, 32, 0, -4, -8, -4, 8, 8, 8, .5);
        List<Posed> torso = worn ? scene : focus;
        part(torso, skin, body, 16, 16, -4, 0, -2, 8, 12, 4, 0);
        part(torso, skin, arm, 40, 16, -3, -2, -2, 4, 12, 4, 0);
        part(torso, skin, multiply(body, translate(5 / 16.0, 2 / 16.0, 0)), 32, 48, -1, -2, -2, 4, 12, 4, 0);
        part(scene, skin, multiply(body, translate(-1.9 / 16, 12 / 16.0, 0)), 0, 16, -2, 0, -2, 4, 12, 4, 0);
        part(scene, skin, multiply(body, translate(1.9 / 16, 12 / 16.0, 0)), 16, 48, -2, 0, -2, 4, 12, 4, 0);
        if (worn) {
            double[] hat =
                    multiply(multiply(body, translate(0, -.25, 0)), multiply(rotate(0, 180, 0), scale(.625, -.625, -.625)));
            for (Layer l : layers)
                if (l.skull()) // Skulls replace the head outright and ignore the head display transform.
                    for (Quad q : l.quads()) focus.add(new Posed(q, multiply(body, scale(1.1875, 1.1875, 1.1875)), STUDIO, true));
                else add(focus, List.of(l), hat, "head", STUDIO, true);
        } else {
            double[] hand =
                    multiply(multiply(arm, rotate(-90, 0, 0)), multiply(rotate(0, 180, 0), translate(1 / 16.0, 2 / 16.0, -10 / 16.0)));
            add(focus, layers, hand, "thirdperson_righthand", STUDIO, true);
        }
        scene.addAll(focus);
        double[][] b = bounds(focus);
        frame(canvas, scene, focus, translate(0, -(b[0][1] + b[1][1]) / 2, 0), yaw, pitch, .86);
    }

    private static void part(
            List<Posed> out, Texture skin, double[] pose, int u, int v, double x, double y, double z, double w,
            double h, double d, double grow) {
        List<Quad> quads = new ArrayList<>();
        box(quads, skin, 64, 64, u, v, x, y, z, w, h, d, grow, false);
        for (Quad q : quads) out.add(new Posed(q, pose, STUDIO, false));
    }

    private static void add(
            List<Posed> out, List<Layer> layers, double[] pose, String context, double[][] lights, boolean glows) {
        for (Layer l : layers) {
            double[] m = multiply(multiply(pose, display(l.display(), context)), l.local());
            for (Quad q : l.quads()) out.add(new Posed(q, m, lights, glows));
        }
    }

    private static double[][] bounds(List<Posed> scene) {
        double[][] b = {{1e9, 1e9, 1e9}, {-1e9, -1e9, -1e9}};
        for (Posed q : scene)
            for (double[] c : q.quad.p()) {
                double[] p = apply(q.pose, c[0], c[1], c[2]);
                for (int i = 0; i < 3; i++) {
                    b[0][i] = Math.min(b[0][i], p[i]);
                    b[1][i] = Math.max(b[1][i], p[i]);
                }
            }
        return b;
    }

    /** Fits every yaw at once, so a sequence of turntable frames neither zooms nor wobbles. */
    private static void frame(
            Canvas canvas, List<Posed> scene, List<Posed> focus, double[] centre, double yaw, double pitch, double fill) {
        double cos = Math.cos(Math.toRadians(pitch)), sin = Math.abs(Math.sin(Math.toRadians(pitch)));
        double across = 1e-6, low = 1e9, high = -1e9;
        for (Posed q : focus)
            for (double[] c : q.quad.p()) {
                double[] p = apply(q.pose, c[0], c[1], c[2]);
                double r = Math.hypot(p[0] + centre[3], p[2] + centre[11]), y = (p[1] + centre[7]) * cos;
                across = Math.max(across, r);
                low = Math.min(low, y - r * sin);
                high = Math.max(high, y + r * sin);
            }
        double scale = fill * Math.min(canvas.width / (2 * across), canvas.height / Math.max(1e-6, high - low));
        canvas.backdrop();
        canvas.orthographic(scale, 0, (low + high) / 2);
        canvas.draw(scene, multiply(multiply(rotate(pitch, 0, 0), rotate(0, yaw, 0)), centre));
    }

    private static double[] unit(double x, double y, double z) {
        double n = Math.sqrt(x * x + y * y + z * z);
        return new double[] {x / n, y / n, z / n};
    }

    /** Supersampled colour and depth, with nearest-texel sampling as in game. */
    private static final class Canvas {
        private static final double NEAR = .05;
        final int width, height;
        private final int ss, w, h;
        private final float[] rgb;
        private final double[] depth; // Larger is nearer.
        private boolean perspective;
        private double scale, cx, cy;
        private int x0, y0, x1, y1;

        Canvas(int width, int height, int ss) {
            this.width = width;
            this.height = height;
            this.ss = ss;
            w = width * ss;
            h = height * ss;
            rgb = new float[w * h * 3];
            depth = new double[w * h];
            Arrays.fill(depth, Double.NEGATIVE_INFINITY);
            x1 = w;
            y1 = h;
        }

        /** A mid slate, lighter behind the subject, so both black and white items keep their outline. */
        void backdrop() {
            for (int y = 0, i = 0; y < h; y++)
                for (int x = 0; x < w; x++) {
                    double dx = (x + .5) / w - .5, dy = (y + .5) / h - .46;
                    double t = Math.min(1, Math.sqrt(dx * dx + dy * dy) * 1.5);
                    rgb[i++] = (float) (126 - 58 * t);
                    rgb[i++] = (float) (132 - 60 * t);
                    rgb[i++] = (float) (143 - 62 * t);
                }
        }

        /** The inventory slot's own colours: a dark top-left bevel, a light bottom-right one. */
        void slot(double pixel) {
            double left = width / 2.0 - 9 * pixel, top = height / 2.0 - 9 * pixel;
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++) {
                    int u = (int) Math.floor(((x + .5) / ss - left) / pixel);
                    int v = (int) Math.floor(((y + .5) / ss - top) / pixel);
                    if (u < 0 || v < 0 || u > 17 || v > 17) continue;
                    boolean dark = u == 0 && v < 17 || v == 0 && u < 17, light = u == 17 && v > 0 || v == 17 && u > 0;
                    Arrays.fill(rgb, (y * w + x) * 3, (y * w + x) * 3 + 3, dark ? 55 : light ? 255 : 139);
                }
        }

        void clip(double half) {
            x0 = (int) Math.max(0, Math.round((width / 2.0 - half) * ss));
            x1 = (int) Math.min(w, Math.round((width / 2.0 + half) * ss));
            y0 = (int) Math.max(0, Math.round((height / 2.0 - half) * ss));
            y1 = (int) Math.min(h, Math.round((height / 2.0 + half) * ss));
        }

        void orthographic(double pixelsPerBlock, double x, double y) {
            perspective = false;
            scale = pixelsPerBlock * ss;
            cx = x;
            cy = y;
        }

        /** Vertical field of view, as in game, widened for images narrower than 16:9 so the hand stays in. */
        void perspective(double fov) {
            perspective = true;
            scale = Math.min(h, w * 9 / 16.0) / 2 / Math.tan(Math.toRadians(fov / 2));
        }

        private record Face(double[][] v, Texture t, double[] lit, boolean blended, double far) {}

        void draw(List<Posed> scene, double[] camera) {
            List<Face> blended = new ArrayList<>();
            for (Posed posed : scene) {
                Quad q = posed.quad;
                double[] m = multiply(camera, posed.pose);
                double[][] v = new double[4][];
                double far = 0;
                for (int i = 0; i < 4; i++) {
                    double[] p = apply(m, q.p()[i][0], q.p()[i][1], q.p()[i][2]);
                    v[i] = new double[] {p[0], p[1], p[2], q.uv()[i][0], q.uv()[i][1]};
                    far -= p[2] / 4;
                }
                double[] n = q.normal();
                double[] o = apply(m, 0, 0, 0), e = apply(m, n[0], n[1], n[2]);
                double nx = e[0] - o[0], ny = e[1] - o[1], nz = e[2] - o[2];
                double length = Math.max(1e-9, Math.sqrt(nx * nx + ny * ny + nz * nz)), light = 0;
                for (double[] l : posed.lights) light += Math.max(0, (nx * l[0] + ny * l[1] + nz * l[2]) / length);
                light = Math.min(1, light * .6 + .4);
                if (posed.glows && q.emission() > 0) light = Math.max(light, .4 + .6 * q.emission() / 15);
                double[] lit = {
                    (q.tint() >> 16 & 255) / 255.0 * light, (q.tint() >> 8 & 255) / 255.0 * light, (q.tint() & 255) / 255.0 * light
                };
                if (perspective) v = nearClip(v);
                if (v.length < 3 || q.culled() && away(v)) continue;
                Face face = new Face(v, q.texture(), lit, false, far);
                if (fill(face)) blended.add(new Face(v, q.texture(), lit, true, far));
            }
            blended.sort(Comparator.comparingDouble(Face::far).reversed());
            for (Face f : blended) fill(f);
        }

        private static double[][] nearClip(double[][] v) {
            List<double[]> out = new ArrayList<>();
            for (int i = 0; i < v.length; i++) {
                double[] a = v[i], b = v[(i + 1) % v.length];
                double da = -a[2] - NEAR, db = -b[2] - NEAR;
                if (da >= 0) out.add(a);
                if (da >= 0 != db >= 0) {
                    double[] c = new double[5];
                    for (int k = 0; k < 5; k++) c[k] = a[k] + (b[k] - a[k]) * da / (da - db);
                    out.add(c);
                }
            }
            return out.toArray(double[][]::new);
        }

        private double[] project(double[] v) {
            double k = perspective ? scale / -v[2] : scale;
            double q = perspective ? 1 / -v[2] : 1;
            return new double[] {w / 2.0 + (v[0] - cx) * k, h / 2.0 - (v[1] - cy) * k, q, perspective ? q : v[2], v[3] * q, v[4] * q};
        }

        private boolean away(double[][] v) {
            double area = 0;
            for (int i = 0; i < v.length; i++) {
                double[] a = project(v[i]), b = project(v[(i + 1) % v.length]);
                area += a[0] * b[1] - b[0] * a[1];
            }
            return area >= 0;
        }

        /** Draws opaque texels, or the blended ones; returns whether any blended texels were seen. */
        private boolean fill(Face f) {
            double u0 = 1e9, u1 = -1e9, v0 = 1e9, v1 = -1e9;
            double[][] s = new double[f.v.length][];
            for (int i = 0; i < s.length; i++) {
                s[i] = project(f.v[i]);
                u0 = Math.min(u0, f.v[i][3]);
                u1 = Math.max(u1, f.v[i][3]);
                v0 = Math.min(v0, f.v[i][4]);
                v1 = Math.max(v1, f.v[i][4]);
            }
            // Stay inside the face's own texels: rounding on an edge must not pull in a neighbour.
            double tiny = 1e-6;
            boolean found = false;
            for (int i = 2; i < s.length; i++) {
                double[] a = s[0], b = s[i - 1], c = s[i];
                double d = (b[1] - c[1]) * (a[0] - c[0]) + (c[0] - b[0]) * (a[1] - c[1]);
                if (Math.abs(d) < 1e-9) continue;
                int left = (int) Math.max(x0, Math.floor(Math.min(a[0], Math.min(b[0], c[0]))));
                int right = (int) Math.min(x1 - 1, Math.ceil(Math.max(a[0], Math.max(b[0], c[0]))));
                int top = (int) Math.max(y0, Math.floor(Math.min(a[1], Math.min(b[1], c[1]))));
                int bottom = (int) Math.min(y1 - 1, Math.ceil(Math.max(a[1], Math.max(b[1], c[1]))));
                for (int y = top; y <= bottom; y++)
                    for (int x = left; x <= right; x++) {
                        double px = x + .5 - c[0], py = y + .5 - c[1];
                        double l0 = ((b[1] - c[1]) * px + (c[0] - b[0]) * py) / d;
                        double l1 = ((c[1] - a[1]) * px + (a[0] - c[0]) * py) / d;
                        double l2 = 1 - l0 - l1;
                        if (l0 < -1e-9 || l1 < -1e-9 || l2 < -1e-9) continue;
                        int at = y * w + x;
                        double z = l0 * a[3] + l1 * b[3] + l2 * c[3];
                        if (z < depth[at] - 1e-7) continue;
                        double q = l0 * a[2] + l1 * b[2] + l2 * c[2];
                        double u = Math.clamp((l0 * a[4] + l1 * b[4] + l2 * c[4]) / q, u0 + tiny, Math.max(u0 + tiny, u1 - tiny));
                        double v = Math.clamp((l0 * a[5] + l1 * b[5] + l2 * c[5]) / q, v0 + tiny, Math.max(v0 + tiny, v1 - tiny));
                        int texel =
                                f.t.at(
                                        Math.clamp((int) Math.floor(u * f.t.w()), 0, f.t.w() - 1),
                                        Math.clamp((int) Math.floor(v * f.t.h()), 0, f.t.h() - 1));
                        int alpha = texel >>> 24;
                        if (alpha < 26) continue; // The item shaders' 0.1 alpha cutout.
                        if (alpha < 255 != f.blended) {
                            found |= alpha < 255;
                            continue;
                        }
                        double k = alpha / 255.0;
                        for (int ch = 0; ch < 3; ch++) {
                            double value = (texel >> 16 - 8 * ch & 255) * f.lit[ch];
                            rgb[at * 3 + ch] = (float) (rgb[at * 3 + ch] * (1 - k) + value * k);
                        }
                        if (!f.blended) depth[at] = z;
                    }
            }
            return found;
        }

        BufferedImage image() {
            BufferedImage out = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < height; y++)
                for (int x = 0; x < width; x++) {
                    int pixel = 0;
                    for (int ch = 0; ch < 3; ch++) {
                        float sum = 0;
                        for (int j = 0; j < ss; j++)
                            for (int i = 0; i < ss; i++) sum += rgb[((y * ss + j) * w + x * ss + i) * 3 + ch];
                        pixel = pixel << 8 | Math.clamp(Math.round(sum / (ss * ss)), 0, 255);
                    }
                    out.setRGB(x, y, pixel);
                }
            return out;
        }
    }
}
