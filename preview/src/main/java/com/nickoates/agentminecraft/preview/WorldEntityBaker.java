package com.nickoates.agentminecraft.preview;

import static com.nickoates.agentminecraft.preview.ItemModels.apply;
import static com.nickoates.agentminecraft.preview.ItemModels.multiply;
import static com.nickoates.agentminecraft.preview.ItemModels.rotate;
import static com.nickoates.agentminecraft.preview.ItemModels.scale;
import static com.nickoates.agentminecraft.preview.ItemModels.translate;

import com.nickoates.agentminecraft.preview.WorldEntities.Display;
import com.nickoates.agentminecraft.preview.WorldEntities.Entity;
import com.nickoates.agentminecraft.preview.WorldEntities.Frame;
import com.nickoates.agentminecraft.preview.WorldEntities.Painting;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Poses saved entities as extra models for the world renderer. Each entity becomes one model
 * anchored at the cell that holds its position, where the client also samples its light. Poses
 * follow the 26.4 client's display, item frame and painting renderers; shading is the block
 * renderer's per-face approximation rather than the entity shader.
 */
final class WorldEntityBaker {
    /** An entity model placed with its local origin at the corner of world cell x, y, z. */
    record Prop(int model, int x, int y, int z) {}

    /** Block geometry with entity models and textures appended, and where to put them. */
    record Scene(Baked baked, List<Prop> props) {}

    private static final double[] SHADE = {0.5, 1, 0.8, 0.8, 0.6, 0.6};
    private static final double[][] NORMALS = {
        {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}
    };
    private static final float[] YROT = {0, 0, 180, 0, 90, 270}; // Direction.toYRot by 3D index

    private final Assets assets;
    private final Baked blocks;
    private final ItemModels items;
    private final WorldView view;
    private final List<Baked.Texture> textures;
    private final List<List<Baked.Quad>> models;
    private final Map<ItemModels.Texture, Integer> textureIds = new IdentityHashMap<>();
    private final Set<String> notes = new TreeSet<>();

    private WorldEntityBaker(Assets assets, Baked blocks, WorldView view) {
        this.assets = assets;
        this.blocks = blocks;
        this.view = view;
        items = new ItemModels(assets);
        textures = new ArrayList<>(blocks.textures());
        models = new ArrayList<>(blocks.models());
    }

    /**
     * Reads entities from {@code source} and bakes them with the scene's block states. The
     * convenience path for the world command: it replaces {@code Baker.bake(assets, states)}. A
     * null source bakes blocks only.
     */
    static Scene load(Assets assets, Path source, List<String> states, WorldView view)
            throws Exception {
        List<Entity> entities = source == null ? List.of() : WorldEntities.read(source, view);
        Set<String> all = new LinkedHashSet<>(states);
        all.addAll(WorldEntities.blockStates(entities));
        return bake(assets, Baker.bake(assets, List.copyOf(all)), entities, view);
    }

    /** {@code blocks} must hold every state in {@link WorldEntities#blockStates}. */
    static Scene bake(Assets assets, Baked blocks, List<Entity> entities, WorldView view) {
        if (entities.isEmpty()) return new Scene(blocks, List.of());
        WorldEntityBaker b = new WorldEntityBaker(assets, blocks, view);
        List<Prop> props = new ArrayList<>();
        for (Entity e : entities) {
            List<Baked.Quad> quads = new ArrayList<>();
            int ax = (int) Math.floor(e.x()),
                    ay = (int) Math.floor(e.y()),
                    az = (int) Math.floor(e.z());
            double[] at = translate(e.x() - ax, e.y() - ay, e.z() - az);
            try {
                switch (e) {
                    case Display d -> b.display(quads, d, at);
                    case Frame f -> b.frame(quads, f, at);
                    case Painting p -> b.painting(quads, p, at);
                }
            } catch (Exception problem) {
                b.notes.add(describe(e) + ": " + problem.getMessage());
                continue;
            }
            if (quads.isEmpty()) continue;
            b.models.add(Collections.unmodifiableList(quads));
            props.add(new Prop(b.models.size() - 1, ax, ay, az));
        }
        b.notes.forEach(n -> System.err.println("preview: entity approximate: " + n));
        return new Scene(
                new Baked(
                        Collections.unmodifiableList(b.textures),
                        Collections.unmodifiableList(b.models),
                        blocks.states()),
                List.copyOf(props));
    }

    private static String describe(Entity e) {
        String what =
                switch (e) {
                    case Display d ->
                            d.blockState() != null
                                    ? "block display " + d.blockState()
                                    : "item display " + d.item().model();
                    case Frame f -> "item frame";
                    case Painting p -> "painting " + p.variant();
                };
        return String.format("%s at %.2f %.2f %.2f", what, e.x(), e.y(), e.z());
    }

    // ---------------------------------------------------------------- poses

    private void display(List<Baked.Quad> out, Display d, double[] at) throws IOException {
        float yaw = d.yaw(), pitch = d.pitch();
        float cameraYaw = (float) view.yaw() - 180, cameraPitch = (float) -view.pitch();
        switch (d.billboard()) {
            case "horizontal" -> pitch = cameraPitch;
            case "vertical" -> yaw = cameraYaw;
            case "center" -> {
                yaw = cameraYaw;
                pitch = cameraPitch;
            }
            default -> {}
        }
        if (!d.billboard().equals("fixed")) notes.add("billboards face this preview's camera");
        double[] pose =
                multiply(
                        multiply(at, multiply(rotate(0, -yaw, 0), rotate(pitch, 0, 0))),
                        d.transformation());
        if (d.blockState() != null) block(out, d.blockState(), pose, d.light());
        else {
            if (d.context().endsWith("lefthand"))
                notes.add("left-hand item displays use the right-hand pose");
            item(out, d.item(), context(d.context()), multiply(pose, rotate(0, 180, 0)), d.light());
        }
    }

    private static String context(String display) {
        return display.equals("thirdperson_lefthand")
                ? "thirdperson_righthand"
                : display.equals("firstperson_lefthand") ? "firstperson_righthand" : display;
    }

    private void frame(List<Baked.Quad> out, Frame f, double[] at) throws IOException {
        double[] step = NORMALS[f.facing()];
        boolean flat = f.facing() >= 2;
        double xRot = flat ? 0 : f.facing() == 1 ? -90 : 90,
                yRot = flat ? 180 - YROT[f.facing()] : 180;
        double[] pose =
                multiply(
                        multiply(
                                at,
                                translate(step[0] * .46875, step[1] * .46875, step[2] * .46875)),
                        multiply(rotate(xRot, 0, 0), rotate(0, yRot, 0)));
        int light = f.glow() ? 15 | 15 << 4 : -1;
        if (!f.invisible())
            block(
                    out,
                    WorldEntities.frameState(f),
                    multiply(pose, translate(-.5, -.5, -.5)),
                    light);
        if (f.item() == null) return;
        if (ItemModels.bare(f.item().model()).equals("filled_map")) {
            notes.add(
                    "framed maps show an empty map frame: map contents are not saved with the"
                        + " entity");
            return;
        }
        double[] held =
                multiply(
                        multiply(pose, translate(0, 0, f.invisible() ? .5 : .4375)),
                        multiply(rotate(0, 0, f.rotation() * 45), scale(.5, .5, .5)));
        item(out, f.item(), "fixed", held, light);
    }

    /**
     * The front shows the variant's art across its blocks; the back and rim show the wood.
     * Paintings are 1/16 deep and centred on their position. Sizes follow the art's pixel density
     * relative to the 1x1 back.
     */
    private void painting(List<Baked.Quad> out, Painting p, double[] at) throws IOException {
        String variant = Assets.id(p.variant());
        int colon = variant.indexOf(':');
        String id = variant.substring(0, colon + 1) + "painting/" + variant.substring(colon + 1);
        if (assets.read("textures", id, ".png") == null)
            notes.add(
                    "painting "
                            + variant
                            + " has no texture at textures/"
                            + id.substring(colon + 1)
                            + ".png;"
                            + " data-driven variants with other asset IDs are not resolved");
        ItemModels.Texture art = items.texture(id);
        ItemModels.Texture back = items.texture("minecraft:painting/back");
        int density = Math.max(1, back.w());
        int w = Math.max(1, Math.round(art.w() / (float) density)),
                h = Math.max(1, Math.round(art.h() / (float) density));
        double[] pose = multiply(at, rotate(0, -YROT[p.facing()], 0));
        double x0 = -w / 2.0, y0 = -h / 2.0, near = 1 / 32.0, rim = 1 / 16.0;
        List<ItemModels.Quad> quads = new ArrayList<>();
        quads.add(
                rect(
                        art,
                        new double[] {x0, -y0, near},
                        new double[] {w, 0, 0},
                        new double[] {0, -h, 0},
                        3,
                        0,
                        0,
                        1,
                        1));
        for (int i = 0; i < w; i++)
            for (int j = 0; j < h; j++)
                quads.add(
                        rect(
                                back,
                                new double[] {x0 + i + 1, -y0 - j, -near},
                                new double[] {-1, 0, 0},
                                new double[] {0, -1, 0},
                                2,
                                0,
                                0,
                                1,
                                1));
        for (int i = 0; i < w; i++) {
            quads.add(
                    rect(
                            back,
                            new double[] {x0 + i, -y0, -near},
                            new double[] {1, 0, 0},
                            new double[] {0, 0, rim},
                            1,
                            0,
                            0,
                            1,
                            rim));
            quads.add(
                    rect(
                            back,
                            new double[] {x0 + i, y0, near},
                            new double[] {1, 0, 0},
                            new double[] {0, 0, -rim},
                            0,
                            0,
                            0,
                            1,
                            rim));
        }
        for (int j = 0; j < h; j++) {
            quads.add(
                    rect(
                            back,
                            new double[] {x0, -y0 - j, -near},
                            new double[] {0, 0, rim},
                            new double[] {0, -1, 0},
                            4,
                            0,
                            0,
                            rim,
                            1));
            quads.add(
                    rect(
                            back,
                            new double[] {-x0, -y0 - j, near},
                            new double[] {0, 0, -rim},
                            new double[] {0, -1, 0},
                            5,
                            0,
                            0,
                            rim,
                            1));
        }
        for (ItemModels.Quad q : quads) itemQuad(out, q, pose, -1);
    }

    /** A rectangle from a corner and two edges, with UVs u0,v0 at the corner and u1,v1 opposite. */
    private static ItemModels.Quad rect(
            ItemModels.Texture t,
            double[] p,
            double[] eu,
            double[] ev,
            int facing,
            double u0,
            double v0,
            double u1,
            double v1) {
        double[] b = {p[0] + ev[0], p[1] + ev[1], p[2] + ev[2]},
                c = {b[0] + eu[0], b[1] + eu[1], b[2] + eu[2]};
        double[] d = {p[0] + eu[0], p[1] + eu[1], p[2] + eu[2]};
        return new ItemModels.Quad(
                new double[][] {p, b, c, d},
                new double[][] {{u0, v0}, {u0, v1}, {u1, v1}, {u1, v0}},
                NORMALS[facing],
                t,
                0xffffff,
                0,
                true);
    }

    // ---------------------------------------------------------------- geometry

    /** A baked block state's first choice of each part, posed in a 0..1 cell space. */
    private void block(List<Baked.Quad> out, String state, double[] pose, int light) {
        Baked.State s = blocks.states().get(state);
        if (s == null)
            throw new IllegalArgumentException("block state " + state + " was not baked");
        double[] normals = normalMatrix(pose);
        if (normals == null) return;
        for (List<Baked.Choice> part : s.parts()) {
            if (part.isEmpty()) continue;
            for (Baked.Quad q : blocks.models().get(WorldRendererScene.pick(part, 0, 0, 0))) {
                double[] p = apply(pose, q.p().x(), q.p().y(), q.p().z());
                double[] eu = linear(pose, q.eu()), ev = linear(pose, q.ev());
                double[] n = unit(linear(normals, q.n()));
                if (n == null) continue;
                int facing = nearest(n);
                boolean directional = Math.abs(q.shade() - SHADE[q.facing()]) < 1e-6;
                out.add(
                        quad(
                                p,
                                eu,
                                ev,
                                n,
                                q.u(),
                                q.v(),
                                q.uu(),
                                q.uv(),
                                q.vu(),
                                q.vv(),
                                q.tint(),
                                directional ? (float) SHADE[facing] : q.shade(),
                                q.tex(),
                                q.glow(),
                                light,
                                facing));
            }
        }
    }

    private void item(
            List<Baked.Quad> out,
            WorldEntities.Item stack,
            String context,
            double[] pose,
            int light)
            throws IOException {
        List<ItemModels.Layer> layers;
        try {
            layers =
                    items.item(
                            Assets.id(stack.model()),
                            new ItemModels.Context(context, 0, stack.flag()));
        } catch (RuntimeException e) {
            throw new IOException(e.getMessage(), e);
        }
        for (ItemModels.Layer l : layers) {
            double[] m =
                    multiply(multiply(pose, ItemModels.display(l.display(), context)), l.local());
            for (ItemModels.Quad q : l.quads()) itemQuad(out, q, m, light);
        }
    }

    /**
     * Overlays that are visible from behind get a second, reversed face because the tracer culls
     * back faces.
     */
    private void itemQuad(List<Baked.Quad> out, ItemModels.Quad q, double[] m, int light) {
        double[][] c = new double[4][];
        for (int i = 0; i < 4; i++) c[i] = apply(m, q.p()[i][0], q.p()[i][1], q.p()[i][2]);
        double[] eu = minus(c[3], c[0]), ev = minus(c[1], c[0]);
        double[] normals = normalMatrix(m);
        if (normals == null) return;
        double[] lit = unit(linear(normals, q.normal()));
        double[] n =
                unit(
                        new double[] {
                            ev[1] * eu[2] - ev[2] * eu[1],
                            ev[2] * eu[0] - ev[0] * eu[2],
                            ev[0] * eu[1] - ev[1] * eu[0]
                        });
        if (lit == null || n == null) return;
        if (n[0] * lit[0] + n[1] * lit[1] + n[2] * lit[2] < 0)
            n = new double[] {-n[0], -n[1], -n[2]};
        double[][] uv = q.uv();
        int tex = texture(q.texture()), facing = nearest(lit);
        Baked.V tint =
                new Baked.V(
                        (q.tint() >> 16 & 255) / 255f,
                        (q.tint() >> 8 & 255) / 255f,
                        (q.tint() & 255) / 255f);
        float u = (float) uv[0][0], v = (float) uv[0][1];
        float uu = (float) (uv[3][0] - uv[0][0]), uv1 = (float) (uv[3][1] - uv[0][1]);
        float vu = (float) (uv[1][0] - uv[0][0]), vv = (float) (uv[1][1] - uv[0][1]);
        out.add(
                quad(
                        c[0],
                        eu,
                        ev,
                        n,
                        u,
                        v,
                        uu,
                        uv1,
                        vu,
                        vv,
                        tint,
                        (float) SHADE[facing],
                        tex,
                        q.emission(),
                        light,
                        facing));
        if (!q.culled()) {
            double[] back = {-n[0], -n[1], -n[2]};
            int behind = nearest(back);
            out.add(
                    quad(
                            c[0],
                            eu,
                            ev,
                            back,
                            u,
                            v,
                            uu,
                            uv1,
                            vu,
                            vv,
                            tint,
                            (float) SHADE[behind],
                            tex,
                            q.emission(),
                            light,
                            behind));
        }
    }

    /**
     * Entity quads skip smooth lighting: AO -1 takes the light of the anchor cell, raised by an
     * element's own emission, and AO -2 holds a brightness override in GLOW as block | sky &lt;&lt;
     * 4.
     */
    private static Baked.Quad quad(
            double[] p,
            double[] eu,
            double[] ev,
            double[] n,
            float u,
            float v,
            float uu,
            float uv,
            float vu,
            float vv,
            Baked.V tint,
            float shade,
            int tex,
            int glow,
            int light,
            int facing) {
        int ao = light < 0 ? -1 : -2;
        int lit = light < 0 ? glow : Math.max(light & 15, Math.min(glow, 15)) | light & 0xF0;
        return new Baked.Quad(
                vec(p), vec(eu), vec(ev), vec(n), u, v, uu, uv, vu, vv, tint, shade, tex, -1, lit,
                ao, 0, facing);
    }

    private int texture(ItemModels.Texture t) {
        Integer known = textureIds.get(t);
        if (known != null) return known;
        byte[] rgba = new byte[t.w() * t.h() * 4];
        boolean soft = false;
        for (int i = 0; i < t.argb().length; i++) {
            int c = t.argb()[i], a = c >>> 24;
            rgba[i * 4] = (byte) (c >> 16);
            rgba[i * 4 + 1] = (byte) (c >> 8);
            rgba[i * 4 + 2] = (byte) c;
            rgba[i * 4 + 3] = (byte) a;
            soft |= a > 25 && a < 230;
        }
        textures.add(new Baked.Texture(t.w(), t.h(), soft, rgba));
        textureIds.put(t, textures.size() - 1);
        return textures.size() - 1;
    }

    // ---------------------------------------------------------------- arithmetic

    /**
     * The inverse transpose of a pose's linear part, which carries normals; null when the pose
     * flattens space.
     */
    static double[] normalMatrix(double[] m) {
        double a = m[0],
                b = m[1],
                c = m[2],
                d = m[4],
                e = m[5],
                f = m[6],
                g = m[8],
                h = m[9],
                i = m[10];
        double det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
        if (Math.abs(det) < 1e-12) return null;
        // Cofactors divided by the determinant: the inverse transpose, laid out like a pose.
        return new double[] {
            (e * i - f * h) / det,
            -(d * i - f * g) / det,
            (d * h - e * g) / det,
            0,
            -(b * i - c * h) / det,
            (a * i - c * g) / det,
            -(a * h - b * g) / det,
            0,
            (b * f - c * e) / det,
            -(a * f - c * d) / det,
            (a * e - b * d) / det,
            0,
            0,
            0,
            0,
            1
        };
    }

    private static double[] linear(double[] m, Baked.V v) {
        return linear(m, new double[] {v.x(), v.y(), v.z()});
    }

    private static double[] linear(double[] m, double[] v) {
        return new double[] {
            m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
            m[4] * v[0] + m[5] * v[1] + m[6] * v[2],
            m[8] * v[0] + m[9] * v[1] + m[10] * v[2]
        };
    }

    private static double[] minus(double[] a, double[] b) {
        return new double[] {a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    private static double[] unit(double[] v) {
        double l = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        return l < 1e-12 ? null : new double[] {v[0] / l, v[1] / l, v[2] / l};
    }

    private static int nearest(double[] n) {
        int best = 0;
        for (int d = 1; d < 6; d++)
            if (n[0] * NORMALS[d][0] + n[1] * NORMALS[d][1] + n[2] * NORMALS[d][2]
                    > n[0] * NORMALS[best][0] + n[1] * NORMALS[best][1] + n[2] * NORMALS[best][2])
                best = d;
        return best;
    }

    private static Baked.V vec(double[] v) {
        return new Baked.V((float) v[0], (float) v[1], (float) v[2]);
    }
}
